package aeonics.http.protocol;

import java.io.ByteArrayOutputStream;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

import aeonics.data.Data;
import aeonics.entity.Message;
import aeonics.http.HttpResponse;
import aeonics.http.HttpServer;
import aeonics.manager.Executor;
import aeonics.manager.Logger;
import aeonics.manager.Manager;
import aeonics.manager.Network;
import aeonics.manager.Timeout;
import aeonics.util.Callback;
import aeonics.util.Json;
import aeonics.util.StringUtils;

public class Http1 implements HttpProtocol
{
	private Network.Connection connection = null;
	public Network.Connection connection() { return connection; }

	private Callback<Message, HttpProtocol> onRequest = new Callback<>(this);
	public Callback<Message, HttpProtocol> onRequest() { return onRequest; }
	
	private AtomicBoolean busy = new AtomicBoolean(false);
	private State parseState = new State();
	
	/**
	 * A request is processed and not answered yet. Responses are sent in request order (RFC 9112 sec. 9.3.2):
	 * the next request is not processed before, even when it is already read in full.
	 */
	private AtomicBoolean waiting = new AtomicBoolean(false);
	
	/**
	 * The position of the last request processed on the connection, carried by its response in the
	 * {@code sequence} metadata: a response to another request (a second answer to the same one) is not taken
	 * as its answer
	 */
	private AtomicLong sequence = new AtomicLong(0);
	
	/**
	 * Holds a dispatch (waiting set, then pause) and an answer (waiting cleared, then resume) apart: a request
	 * dispatched by another thread between the two steps of an answer would otherwise be resumed while it waits
	 */
	private final Object pausing = new Object();
	
	/**
	 * The time a request has to arrive whole, from its first octet: a client that trickles it does not hold its
	 * connection and its request buffer longer than that
	 */
	private static final long REQUEST_TIME = 30_000;
	
	/**
	 * When the first octet of the request being read arrived, 0 when no request is being read (none started yet,
	 * or the last one is dispatched), -1 once the request is past its time: it is answered 408, never dispatched
	 */
	private final AtomicLong started = new AtomicLong(0);
	
	/**
	 * The bytes read after the request being processed, processed once it is answered
	 */
	private volatile byte[] pending = null;
	
	public Http1(Network.Connection connection)
	{
		this.connection = connection;
		HttpProtocol.watch(this);
		
		this.connection.onReady().then((_null, c) -> read());
		timed.add(new WeakReference<Http1>(this));
	}
	
	/**
	 * The HTTP/1 connections whose requests are timed
	 */
	private static final Queue<WeakReference<Http1>> timed = new ConcurrentLinkedQueue<WeakReference<Http1>>();
	
	/**
	 * One tracker for the requests of every HTTP/1 connection: a request past its time is answered 408 and its
	 * connection closed. It is watched once by the Timeout manager.
	 */
	public static final Timeout.Tracker<Void> deadlines = new Timeout.Tracker<Void>("HTTP/1 request deadline")
	{
		public long delay() { return sweep(); }
	};
	
	/**
	 * Claims the requests past their time and has them answered 408 by the executor, never on the calling thread,
	 * whose writes could wait on a peer that does not read; forgets the closed and collected connections
	 * @return the milliseconds until the next request may be past its time
	 */
	private static long sweep()
	{
		long now = System.currentTimeMillis();
		long shortest = REQUEST_TIME;
		for( Iterator<WeakReference<Http1>> i = timed.iterator(); i.hasNext(); )
		{
			// a failure on one connection must not drop the one tracker of every connection
			try
			{
				Http1 http = i.next().get();
				if( http == null || !http.connection.active() ) { i.remove(); continue; }
				long first = http.started.get();
				if( first <= 0 ) continue;
				long left = first + REQUEST_TIME - now;
				if( left > 0 ) shortest = Math.min(shortest, left);
				else if( http.started.compareAndSet(first, -1) ) Manager.of(Executor.class).normal(http::expire);
			}
			catch(Exception e) { Manager.of(Logger.class).fine(Http1.class, e); }
		}
		return Math.max(10, shortest);
	}
	
	/**
	 * Returns the time left to the request being read to arrive whole
	 * @return the milliseconds left, 0 when the time is over, the full time when no request is being read, or -1 once
	 * the connection is closed
	 */
	private long remaining()
	{
		if( !connection.active() ) return -1;
		long first = started.get();
		if( first == 0 ) return REQUEST_TIME;
		if( first < 0 ) return 0;
		return Math.max(0, first + REQUEST_TIME - System.currentTimeMillis());
	}
	
	/**
	 * Answers a request past its time (RFC 9110 sec. 15.5.9) and closes the connection
	 */
	private void expire()
	{
		try { connection.write("HTTP/1.1 408 " + HttpResponse.reason(408) + "\r\nConnection: close\r\nContent-Length: 0\r\n\r\n"); }
		catch(Exception x) { /* ignore */ }
		try { connection.close(); } catch(Exception x) { /* ignore */ }
	}
	
	/**
	 * Returns whether octets read after the request being processed are held, to be processed once it is answered
	 * @return true if octets are held
	 */
	public boolean holdsOctets() { return pending != null; }
	
	public void responded(Message response)
	{
		synchronized(pausing)
		{
			if( response == null || response.metadata().asLong("sequence") != sequence.get() ) return;
			if( !waiting.compareAndSet(true, false) ) return;
			connection.resume();
		}
		read();
	}
	
	private void read()
	{
		Network.Connection c = connection;
		
		// a closed connection is not read any more, even if data was already queued
		while( c.active() && !waiting.get() && (pending != null || c.hasNext()) )
		{
			if( !busy.compareAndSet(false, true) ) return;
			
			// whether a complete request is being processed, as opposed to being parsed
			boolean processing = false;
			try
			{
				byte[] data = pending;
				pending = null;
				if( data == null ) data = c.next();
				// the first octet of a request starts its time
				if( data != null ) started.compareAndSet(0, System.currentTimeMillis());
				
				reading: for( ; data != null; data = c.next() )
				{
					do
					{
						Message m = parse(data, parseState);
						if( m != null )
						{
							m.connection(c);
							m.metadata().put("sequence", sequence.incrementAndGet());
							// the rest waits for the response, and so does the network: a peer that sends many
							// requests is held back by the transport instead of filling the memory
							data = parseState.remaining;
							if( data != null && data.length > 0 ) pending = data;
							// the request is taken from the clock: one past its time is claimed by the sweep, answered 408, never dispatched
							long first = started.get();
							if( first <= 0 || !started.compareAndSet(first, 0) )
							{
								parseState.reset();
								pending = null;
								return;
							}
							synchronized(pausing)
							{
								waiting.set(true);
								c.pause();
							}
							
							// a handler is called as if asynchronously: it answers its own failures, only an Error reaches this loop.
							// The response may be written before the handler returns: the loop checks again whether to go on
							processing = true;
							onRequest().trigger(m);
							processing = false;
							// a handler may have answered and closed the connection: nothing more is read from it
							if( !c.active() )
							{
								parseState.reset();
								pending = null;
								return;
							}
							break reading;
						}
						else if( parseState.expectContinue )
						{
							// the headers are accepted and the client waits before sending the body
							parseState.expectContinue = false;
							try { c.write("HTTP/1.1 100 Continue\r\n\r\n"); }
							catch(Exception x)
							{
								try { c.close(); } catch(Exception y) { /* ignore */ }
								return;
							}
						}
						data = parseState.remaining;
					} while( data != null && data.length > 0 );
				}
			}
			catch(HttpParseException e)
			{
				Manager.of(Logger.class).fine(HttpServer.class, "Http request parsing error: {}", e.getMessage());
				if( e.status() > 0 )
				{
					try { c.write("HTTP/1.1 " + e.status() + " " + HttpResponse.reason(e.status()) + "\r\nConnection: close\r\nContent-Length: 0\r\n\r\n"); }
					catch(Exception x) { /* ignore */ }
				}
				try { c.close(); } catch(Exception x) { /* ignore */ }
				return;
			}
			catch(Throwable t)
			{
				// an unexpected failure leaves the connection in an unknown state: it is closed. A failure while a
				// complete request was processed is answered first; inside the parser, where the request stands is unknown.
				// Only one request is processed at a time, so the answer cannot fall inside another response
				Manager.of(Logger.class).warning(HttpServer.class, t);
				if( processing )
				{
					try { c.write("HTTP/1.1 500 " + HttpResponse.reason(500) + "\r\nConnection: close\r\nContent-Length: 0\r\n\r\n"); }
					catch(Exception x) { /* ignore */ }
				}
				parseState.reset();
				pending = null;
				try { c.close(); } catch(Exception x) { /* ignore */ }
				return;
			}
			finally
			{
				busy.set(false);
			}
		}
	}
	
	public static class State
	{
		int mark, i, contentLength, length;
		Mode mode = Mode.MODE_1_START;
		Data request = null;
		String lastName = null;
		String authority = null; // the authority of an absolute-form request-target, it replaces Host
		ByteArrayOutputStream partial = new ByteArrayOutputStream();
		
		byte[] remaining = null;
		
		int uriSize, headerSize, bodySize;
		boolean isCR = false; // used in case a \r\n is split in between
		boolean isEncoded = false; // used in case a %xx is split in between
		boolean expectContinue = false; // a 100 Continue is due before the body is read
		
		public void reset()
		{
			mark = i = length = 0;
			uriSize = headerSize = bodySize = 0;
			isCR = isEncoded = expectContinue = false;
			contentLength = -1;
			lastName = authority = null;
			request = Data.map()
				.put("method", "")
				.put("path", "")
				.put("get", Data.map())
				.put("headers", Data.map())
				.put("post", Data.map())
				.put("files", Data.map())
				.put("body", "");
			mode = Mode.MODE_1_START;
			partial.reset();
		}
		public State() { reset(); }
	}
	
	enum Mode
	{
		MODE_1_START,
		MODE_2_METHOD,
		MODE_3_URI,
		MODE_4_QUERYSTRING_NAME,
		MODE_4_QUERYSTRING_VALUE,
		MODE_5_VERSION,
		MODE_6_HEADER_NAME,
		MODE_6_HEADER_VALUE,
		MODE_7_BODY,
		MODE_8_COMPLETE,
	}
	
	/**
	 * A refused request.
	 * <p>A request that does not follow the protocol cannot be trusted to read an answer properly: it is dropped,
	 * the connection is closed without any response. A compliant request that only exceeds a limit of this server
	 * (size of the request line, of the headers or of the body, a transfer coding it does not support) is answered with its status,
	 * then the connection is closed.</p>
	 */
	public static class HttpParseException extends Exception
	{
		/**
		 * A non compliant request: dropped without a response.
		 * @param s the reason, for the logs
		 */
		public HttpParseException(String s)
		{
			super(s);
		}
		
		/**
		 * A compliant request over a limit of this server: answered with the status, then closed.
		 * @param s the reason, for the logs
		 * @param status the status of the answer
		 */
		public HttpParseException(String s, int status)
		{
			super(s);
			this.status = status;
		}
		private int status = 0;
		/**
		 * Returns the status of the answer, or 0 when the request is dropped without a response
		 * @return the status of the answer, or 0 when the request is dropped without a response
		 */
		public int status() { return status; }
	}
	
	private static final int MAX_URI_SIZE = 8000; // rfc7230#section-3.1.1
	private static final int MAX_HEADER_SIZE = 4096; // 4KB
	private static final int MAX_BODY_SIZE = 5242880; // 5MB
	
	/**
	 * Attempts to parse the input HTTP request
	 * @param data some fragment of data, it may be a partial request fragment
	 * @param state the current parsing state
	 * @return a populated message if the request is complete, or null if more data is needed
	 * @throws HttpParseException if an invalid request is encountered
	 */
	public static Message parse(final byte[] data, final State state) throws HttpParseException
	{
		if( data.length == 0 ) return null;
		
		state.mark = state.i = 0;
		state.length = data.length;
		
		try
		{
			switch(state.mode)
			{
				case MODE_1_START: _1_eatWhitespace(data, state);
					// fallthrough
				case MODE_2_METHOD: _2_parseMethod(data, state);
					// fallthrough
				case MODE_3_URI: _3_parseURI(data, state);
					// fallthrough
				case MODE_4_QUERYSTRING_NAME:
					// fallthrough
				case MODE_4_QUERYSTRING_VALUE: _4_parseQueryString(data, state);
					// fallthrough
				case MODE_5_VERSION: _5_parseVersion(data, state);
					// fallthrough
				case MODE_6_HEADER_NAME: 
				case MODE_6_HEADER_VALUE: _6_parseHeaders(data, state);
					// fallthrough
				case MODE_7_BODY: _7_parseBody(data, state);
				    // fallthrough
				default: break;
			}
		}
		catch(Incomplete i)
		{
			/* normal, just proceed */ 
			state.mark = state.i = state.length;
		}
		
		// keep track of remaining data (if any)
		if( state.i < state.length )
			state.remaining = Arrays.copyOfRange(data, state.i, state.length);
		else
			state.remaining = null;

		if( state.mode == Mode.MODE_8_COMPLETE )
		{
			Message m = new Message(state.request.asString("method") + state.request.asString("path"));
			m.content(state.request);
			m.metadata().put("size", state.uriSize + state.headerSize + state.bodySize);
			state.reset();
			return m;
		}
		else
			return null;
	}
	
	private static void _1_eatWhitespace(byte[] data, State state) throws HttpParseException
	{
		byte b = 0;
		
		// RFC 9112 sec. 2.2: empty lines before the request-line are ignored, a leading space is not
		for( ; state.i < state.length; state.i++, state.uriSize++ )
		{
			b = data[state.i];
			if( b == '\r' || b == '\n' )
			{
				if( state.uriSize > MAX_URI_SIZE )
					throw new HttpParseException("First line too long", 414);
				continue;
			}
			
			state.mark = state.i;
			state.mode = Mode.MODE_2_METHOD;
			return;
		}
		throw new Incomplete();
	}
	
	private static void _2_parseMethod(byte[] data, State state) throws HttpParseException
	{
		byte b = 0;
		
		for( ; state.i < state.length; state.i++, state.uriSize++ )
		{
			if( state.uriSize > MAX_URI_SIZE )
				throw new HttpParseException("First line too long", 414);
			
			b = data[state.i];
			if( b < 'A' || b > 'Z' )
			{
				if( b != ' ' ) throw new HttpParseException("Invalid method character " + (int)b);
				
				if( state.partial.size() > 0 )
				{
					state.partial.write(data, state.mark, state.i - state.mark);
					state.request.put("method", new String(state.partial.toByteArray(), StandardCharsets.US_ASCII));
					state.partial.reset();
				}
				else
				{
					if( state.i == state.mark ) throw new HttpParseException("Missing method");
					state.request.put("method", new String(data, state.mark, state.i - state.mark, StandardCharsets.US_ASCII));
				}
				
				// the separator is consumed outside the loop increment: count it toward the request-line size
				state.uriSize++;
				state.mark = ++state.i;
				state.mode = Mode.MODE_3_URI;
				return;
			}
		}
		state.partial.write(data, state.mark, state.length - state.mark);
		throw new Incomplete();
	}
	
	private static void _3_parseURI(byte[] data, State state) throws HttpParseException
	{
		byte b = 0;

		for( ; state.i < state.length; state.i++, state.uriSize++ )
		{
			if( state.uriSize > MAX_URI_SIZE )
				throw new HttpParseException("First line too long", 414);
			
			b = data[state.i];
			if( b == '?' || b == ' ' )
			{
				String path;
				if( state.partial.size() > 0 )
				{
					state.partial.write(data, state.mark, state.i - state.mark);
					path = new String(state.partial.toByteArray(), StandardCharsets.US_ASCII);
					state.partial.reset();
				}
				else
				{
					if( state.i == state.mark ) throw new HttpParseException("Missing path");
					path = new String(data, state.mark, state.i - state.mark, StandardCharsets.US_ASCII);
				}
				
				// RFC 9112 sec. 3.2.4: the asterisk-form is a single asterisk, without a query
				if( b == '?' && path.equals("*") )
					throw new HttpParseException("Query on asterisk-form");
				state.request.put("path", parseTarget(path, state));
				
				// the separator is consumed outside the loop increment: count it toward the request-line size
				state.uriSize++;
				state.mark = ++state.i;
				state.mode = (b == '?' ? Mode.MODE_4_QUERYSTRING_NAME : Mode.MODE_5_VERSION);
				return;
			}
			else if( b == '\r' || b == '\n' )
				throw new HttpParseException("Unexpected EOL in URI");
			else if( b < 0 ) // rfc3986#section-2: a URI is ASCII
				throw new HttpParseException("Non-ASCII character in URI");
			else if( b < 0x20 || b == 0x7F ) // rfc3986#section-2: control characters are not URI characters
				throw new HttpParseException("Control character in URI");
			else if( b == '#' ) // RFC 9112 sec. 3.2: a fragment is never part of a request-target
				throw new HttpParseException("Fragment in URI");
			else if( b == '\\' ) // a backslash is a separator for some path consumers: it could hide a dot-segment
				throw new HttpParseException("Backslash in URI");
		}
		state.partial.write(data, state.mark, state.length - state.mark);
		throw new Incomplete();
	}
	
	private static void _4_parseQueryString(byte[] data, State state) throws HttpParseException
	{
		// switch fall through
		if( state.mode != Mode.MODE_4_QUERYSTRING_NAME && state.mode != Mode.MODE_4_QUERYSTRING_VALUE ) return;
		
		byte b = 0;
		for( ; state.i < state.length; state.i++, state.uriSize++ )
		{
			if( state.uriSize > MAX_URI_SIZE )
				throw new HttpParseException("First line too long", 414);
			
			b = data[state.i];
			if( b == '=' ) // from name to value
			{
				if( state.mode != Mode.MODE_4_QUERYSTRING_NAME )
					continue; // '=' is part of the value
				
				if( state.partial.size() > 0 )
				{
					state.partial.write(data, state.mark, state.i - state.mark);
					state.lastName = new String(state.partial.toByteArray(), StandardCharsets.US_ASCII);
					state.partial.reset();
				}
				else
				{
						state.lastName = new String(data, state.mark, state.i - state.mark, StandardCharsets.US_ASCII);
				}
				
				if( state.isEncoded )
				{
					state.lastName = decodeQuery(state.lastName);
					state.isEncoded = false;
				}
				
				state.mark = state.i+1;
				state.mode = Mode.MODE_4_QUERYSTRING_VALUE;
			}
			else if( b == '&' || b == ' ' ) // end value start new name (or end)
			{				
				if( state.mode == Mode.MODE_4_QUERYSTRING_NAME ) // name without value
				{
					if( state.partial.size() > 0 )
					{
						state.partial.write(data, state.mark, state.i - state.mark);
						state.lastName = new String(state.partial.toByteArray(), StandardCharsets.US_ASCII);
						state.partial.reset();
					}
					else
					{
						if( state.i == state.mark && b == '&' ) { state.mark = state.i+1; continue; } // empty name and value in case of &&
						else if( state.i > state.mark )
							state.lastName = new String(data, state.mark, state.i - state.mark, StandardCharsets.US_ASCII);
						else
							state.lastName = null; // case of ? with nothing after
					}
					
					if( state.lastName != null )
					{
						if( state.isEncoded )
						{
							state.lastName = decodeQuery(state.lastName);
							state.isEncoded = false;
						}
						
						state.request.get("get").put(state.lastName, Data.empty());
						
						state.lastName = null;
						state.mark = state.i+1;
					}
				}
				else
				{
					String value;
					if( state.partial.size() > 0 )
					{
						state.partial.write(data, state.mark, state.i - state.mark);
						value = new String(state.partial.toByteArray(), StandardCharsets.US_ASCII);
						state.partial.reset();
					}
					else
					{
						if( state.i == state.mark ) value = null;
						else value = new String(data, state.mark, state.i - state.mark, StandardCharsets.US_ASCII);
					}
					
					if( state.isEncoded )
					{
						value = decodeQuery(value);
						state.isEncoded = false;
					}
					
					state.request.get("get").put(state.lastName, value);
					
					state.lastName = null;
					state.mark = state.i+1;
					state.mode = Mode.MODE_4_QUERYSTRING_NAME;
				}
				
				if( b == ' ' )
				{
					// the separator is consumed outside the loop increment: count it toward the request-line size
					state.uriSize++;
					state.mark = ++state.i;
					state.mode = Mode.MODE_5_VERSION;
					return;
				}
			}
			else if( b == '\r' || b == '\n' )
				throw new HttpParseException("Unexpected EOL in Query String " + state.mode);
			else if( b < 0 ) // rfc3986#section-2: a URI is ASCII
				throw new HttpParseException("Non-ASCII character in Query String");
			else if( b < 0x20 || b == 0x7F ) // rfc3986#section-2: control characters are not URI characters
				throw new HttpParseException("Control character in Query String");
			else if( b == '#' ) // RFC 9112 sec. 3.2: a fragment is never part of a request-target
				throw new HttpParseException("Fragment in Query String");
			else if( b == '%' || b == '+')
				state.isEncoded = true;
		}
		state.partial.write(data, state.mark, state.length - state.mark);
		throw new Incomplete();
	}
	
	private static void _5_parseVersion(byte[] data, State state) throws HttpParseException
	{
		if( state.length - state.mark + state.partial.size() < 10 ) // 10 chars = HTTP/1.1\r\n
		{
			state.partial.write(data, state.mark, state.length - state.mark);
			throw new Incomplete(); 
		}
		
		int offset = 10 - state.partial.size();
		state.partial.write(data, state.mark, offset);
		String version = new String(state.partial.toByteArray(), StandardCharsets.US_ASCII);
		state.partial.reset();
		
		if( !version.startsWith("HTTP/") )
			throw new HttpParseException("Invalid version");
		
		int major = version.charAt(5) - '0';
		int minor = version.charAt(7) - '0';
		if( major < 0 || major > 9 || version.charAt(6) != '.' || minor < 0 || minor > 9 )
			throw new HttpParseException("Invalid version");
		// this parser speaks HTTP/1.x only, another major version is not a request it can read
		if( major != 1 )
			throw new HttpParseException("Unsupported version");
		
		state.request.put("version", major + (minor / 10.0));
		
		if( version.charAt(8) != '\r' || version.charAt(9) != '\n' )
			throw new HttpParseException("Missing required EOL");
		
		// the version and its CRLF are part of the request-line size, and of its limit
		state.uriSize += 10;
		if( state.uriSize > MAX_URI_SIZE )
			throw new HttpParseException("First line too long", 414);
		state.i = state.mark += offset;
		state.mode = Mode.MODE_6_HEADER_NAME;
	}
	
	private static void _6_parseHeaders(byte[] data, State state) throws HttpParseException
	{
		byte b = 0;
		for( ; state.i < state.length; state.i++, state.headerSize++ )
		{
			// the bytes counted so far, the current one included, must fit the limit
			if( state.headerSize >= MAX_HEADER_SIZE )
				throw new HttpParseException("Headers too long", 431);
				
			b = data[state.i];
			// RFC 9112 sec. 2.2: a bare LF is not a line ending, the request is not compliant
			if( b == '\n' && !state.isCR )
				throw new HttpParseException("Bare LF in headers");
			// RFC 9110 sec. 5.5: a field value holds no control character other than HTAB (NUL included)
			if( state.mode == Mode.MODE_6_HEADER_VALUE && b != '\r' && !state.isCR && (((b & 0xFF) < 0x20 && b != '\t') || b == 0x7F) )
				throw new HttpParseException("Control character in header value");
			if( b == '\r' || state.isCR )
			{
				// a CR carried from the previous read must be followed by LF, never by another CR
				if( b == '\r' && state.isCR )
					throw new HttpParseException("Malformed EOL");
				state.isCR = true;
				if( b == '\r' )
				{
					// if it breaks between \r\n
					if( state.i == state.length-1 )
					{
						state.partial.write(data, state.mark, state.i - state.mark); // not until length to ignore \r
						// the CR is consumed without the loop increment: count it toward the header size
						state.headerSize++;
						throw new Incomplete();
					}
					// the LF is consumed here, outside the loop increment: count it toward the header size
					b = data[++state.i];
					state.headerSize++;
				}
				if( b != '\n' )
					throw new HttpParseException("Malformed EOL");
				
				if( state.mode == Mode.MODE_6_HEADER_NAME )
				{
					if( state.partial.size() > 0 || state.i - state.mark > 1 ) throw new HttpParseException("Invalid headers");
					
					// end of headers: the final LF is consumed here, outside the loop increment, count it toward the header size
					state.headerSize++;
					if( state.headerSize > MAX_HEADER_SIZE )
						throw new HttpParseException("Headers too long", 431);
					// RFC 9112 sec. 3.2.2: the authority of an absolute-form target replaces Host, which must still be sent
					if( state.authority != null && state.request.get("headers").containsKey("host") )
						state.request.get("headers").put("host", state.authority);
					// a Host that is not a valid host is not compliant: it would reach routing, redirects and origins
					if( state.request.get("headers").containsKey("host") && !HttpResponse.isHost(state.request.get("headers").asString("host")) )
						throw new HttpParseException("Invalid Host");
					state.isCR = false;
					state.lastName = null;
					state.mark = ++state.i;
					state.mode = Mode.MODE_7_BODY;
					return;
				}
				else
				{
					String value;
					// RFC 9110 sec. 5.5: obs-text is opaque data, ISO-8859-1 keeps every byte as one char of the same value
					if( state.partial.size() > 0 )
					{
						state.partial.write(data, state.mark, state.i - state.mark);
						value = new String(state.partial.toByteArray(), StandardCharsets.ISO_8859_1);
						state.partial.reset();
					}
					else
					{
						if( state.i == state.mark ) value = "";
						else value = new String(data, state.mark, state.i - state.mark, StandardCharsets.ISO_8859_1);
					}
					value = value.trim();
					
					String name = state.lastName.toLowerCase();
					// RFC 9112 sec. 3.2: more than one Host field is not compliant
					if( name.equals("host") && state.request.get("headers").containsKey(name) )
						throw new HttpParseException("Duplicate Host header");
					// RFC 9110 sec. 8.6: a repeated Content-Length is refused rather than reconciled
					if( name.equals("content-length") && state.request.get("headers").containsKey(name) )
						throw new HttpParseException("Duplicate Content-Length header");
					if( state.request.get("headers").containsKey(name) )
						state.request.get("headers").put(name, state.request.get("headers").asString(name) + "," + value);
					else
						state.request.get("headers").put(name, value);
					
					state.isCR = false;
					state.lastName = null;
					state.mark = state.i+1;
					state.mode = Mode.MODE_6_HEADER_NAME;
				}
			}
			else if( b == ':' && state.mode == Mode.MODE_6_HEADER_NAME )
			{
				if( state.partial.size() > 0 )
				{
					state.partial.write(data, state.mark, state.i - state.mark);
					state.lastName = new String(state.partial.toByteArray(), StandardCharsets.US_ASCII);
					state.partial.reset();
				}
				else
				{
					if( state.i == state.mark ) throw new HttpParseException("Empty header name");
					state.lastName = new String(data, state.mark, state.i - state.mark, StandardCharsets.US_ASCII);
				}
				
				// RFC 9110 sec. 5.1: a field name is a token. This also refuses whitespace before the colon
				// and an obs-fold line, which starts with whitespace (RFC 9112 sec. 5.1 and 5.2)
				if( !isToken(state.lastName) ) throw new HttpParseException("Invalid header name");
				
				state.mark = state.i+1;
				state.mode = Mode.MODE_6_HEADER_VALUE;
			}
		}
		state.partial.write(data, state.mark, state.length - state.mark);
		throw new Incomplete();
	}
	
	private static void _7_parseBody(byte[] data, State state) throws HttpParseException
	{
		if( !state.request.get("headers").containsKey("host") )
			throw new HttpParseException("Missing Host header");
		// RFC 9110 sec. 10.1.1: a single 100-continue is the only expectation, any other value or a repeated one is not compliant (dropped before any limit is answered)
		if( state.request.get("headers").containsKey("expect") && !state.request.get("headers").asString("expect").trim().equalsIgnoreCase("100-continue") )
			throw new HttpParseException("Unsupported expectation");
		if( state.request.get("headers").containsKey("transfer-encoding") )
			throw new HttpParseException("Unsupported header: Transfer-Encoding", 415);
		
		if( state.contentLength < 0 )
		{
			long length = 0;
			if( state.request.get("headers").containsKey("content-length") )
			{
				// RFC 9112 sec. 6.3: a Content-Length that is not 1*DIGIT makes the framing invalid
				String value = state.request.get("headers").asString("content-length");
				if( !StringUtils.isDigit(value) )
					throw new HttpParseException("Invalid Content-Length");
				try { length = Long.parseLong(value); }
				catch(NumberFormatException e) { throw new HttpParseException("Invalid Content-Length"); }
			}
			
			// RFC 9110 sec. 15.5.14
			if( length > MAX_BODY_SIZE )
				throw new HttpParseException("Body too large", 413);
			state.contentLength = (int) length;
			
			// RFC 9110 sec. 10.1.1: a client that sends "Expect: 100-continue" waits for the go-ahead before sending the body.
			// The limits are checked above, so a refusal is answered before any body is sent. An HTTP/1.0 request ignores
			// the expectation, and a body that already started to arrive needs no go-ahead.
			if( state.request.get("headers").containsKey("expect") )
			{
				// a client must not expect a go-ahead for a request without content
				if( length == 0 ) throw new HttpParseException("Expectation without content");
				if( state.request.asDouble("version") >= 1.1 && state.length == state.mark )
					state.expectContinue = true;
			}
		}

		if( state.length - state.mark + state.partial.size() < state.contentLength )
		{
			state.partial.write(data, state.mark, state.length - state.mark);
			throw new Incomplete();
		}
		int len = state.contentLength - state.partial.size();
		state.partial.write(data, state.mark, len);
		state.i += len;
		state.bodySize = state.contentLength;
		// the body is complete: a client that did not wait needs no go-ahead
		state.expectContinue = false;
		// from here on, the entire body is stored in state.partial
		
		// =====================
		// ATTEMPT TO PARSE BODY
		// =====================
		
		String contentType = state.request.get("headers").asString("content-type");
		String mediaType = mediaType(contentType);
		data = state.partial.toByteArray();
		state.partial.reset();
		
		if( mediaType.equals("application/x-www-form-urlencoded") )
		{
			decodeUrlencodedBody(data, state.request);
		}
		else if( mediaType.equals("application/json") )
		{
			Data post = decodeJson(new String(data, StandardCharsets.UTF_8));
			if( post != null && post.isMap() )
				state.request.put("post", post);
			state.request.put("body", new String(data, StandardCharsets.ISO_8859_1));
		}
		else if( mediaType.equals("multipart/form-data") )
		{
			decodeMultipartBody(data, state.request, contentType);
		}
		else // no Content-Type or another type: only the raw body is kept
			state.request.put("body", new String(data, StandardCharsets.ISO_8859_1));
		
		state.mode = Mode.MODE_8_COMPLETE;
	}
	
	/**
	 * Decodes an application/x-www-form-urlencoded body as the WHATWG URL Standard parser does: the body is split
	 * on {@code &}, empty sequences are skipped, then each one is split on its first {@code =}. A name without
	 * {@code =} has an empty value.
	 * @param data the body
	 * @param request the request to fill
	 * @throws HttpParseException if an escape is malformed or the bytes are not valid UTF-8
	 */
	private static void decodeUrlencodedBody(byte[] data, Data request) throws HttpParseException
	{
		for( int start = 0, end = 0; start < data.length; start = end + 1 )
		{
			end = start;
			while( end < data.length && data[end] != '&' ) end++;
			if( end == start ) continue;
			
			int equal = start;
			while( equal < end && data[equal] != '=' ) equal++;
			
			String name = decodeForm(data, start, equal);
			if( equal == end ) request.get("post").put(name, Data.empty());
			else request.get("post").put(name, decodeForm(data, equal + 1, end));
		}
	}
	
	/**
	 * Decodes a multipart/form-data body (RFC 7578 over RFC 2046 sec. 5.1). The boundary is the {@code boundary}
	 * parameter of the Content-Type, 1 to 70 RFC 2046 bchars not ending with a space. Every delimiter is a CRLF
	 * followed by {@code --} and the boundary, except the first one which may open the body. The preamble and the
	 * epilogue are ignored, the body must be closed by the close delimiter, every part has a name. A file part is
	 * kept as raw bytes, a text part is decoded with its charset, UTF-8 when none is given.
	 * @param data the body
	 * @param request the request to fill
	 * @param contentType the Content-Type of the request
	 * @throws HttpParseException if the body is not a well-formed multipart body
	 */
	private static void decodeMultipartBody(byte[] data, Data request, String contentType) throws HttpParseException
	{
		String boundary = parameter(contentType, "boundary");
		if( boundary == null || boundary.isEmpty() || boundary.length() > 70 || boundary.endsWith(" ") )
			throw new HttpParseException("Invalid multipart boundary");
		// RFC 2046 sec. 5.1.1: bchars are letters, digits, '()+_,-./:=? and a space that does not end the boundary
		for( int i = 0; i < boundary.length(); i++ )
		{
			char c = boundary.charAt(i);
			if( !(c >= 'a' && c <= 'z') && !(c >= 'A' && c <= 'Z') && !(c >= '0' && c <= '9') && "'()+_,-./:=? ".indexOf(c) < 0 )
				throw new HttpParseException("Invalid multipart boundary");
		}
		
		byte[] delimiter = ("\r\n--" + boundary).getBytes(StandardCharsets.ISO_8859_1);
		
		// the first delimiter may open the body, without the CRLF that belongs to it
		int i;
		if( data.length >= delimiter.length - 2 && Arrays.equals(data, 0, delimiter.length - 2, delimiter, 2, delimiter.length) ) i = delimiter.length - 2;
		else
		{
			i = indexOf(data, delimiter, 0);
			if( i < 0 )
				throw new HttpParseException("Missing multipart delimiter");
			i += delimiter.length;
		}
		
		while( true )
		{
			// the close delimiter ends the body, the epilogue is ignored
			if( i + 1 < data.length && data[i] == '-' && data[i+1] == '-' )
				return;
			
			// RFC 2046 sec. 5.1.1: transport padding, then CRLF
			while( i < data.length && (data[i] == ' ' || data[i] == '\t') ) i++;
			if( i + 1 >= data.length || data[i] != '\r' || data[i+1] != '\n' )
				throw new HttpParseException("Malformed multipart delimiter");
			i += 2;
			
			String name = null, filename = null, mime = null;
			while( true )
			{
				int eol = indexOf(data, CRLF, i);
				if( eol < 0 )
					throw new HttpParseException("Malformed multipart headers");
				if( eol == i ) { i += 2; break; }
				
				// RFC 7578 sec. 4.2: a file name may be sent as raw UTF-8
				String line = decode(data, i, eol - i, StandardCharsets.UTF_8, "multipart header");
				i = eol + 2;
				for( int c = 0; c < line.length(); c++ )
					if( Character.isISOControl(line.charAt(c)) && line.charAt(c) != '\t' )
						throw new HttpParseException("Control character in multipart header");
				
				int colon = line.indexOf(':');
				if( colon < 1 )
					throw new HttpParseException("Malformed multipart header");
				String header = line.substring(0, colon).strip().toLowerCase(Locale.ROOT);
				String value = line.substring(colon + 1).strip();
				
				if( header.equals("content-type") ) mime = value;
				else if( header.equals("content-disposition") )
				{
					if( !mediaType(value).equals("form-data") )
						throw new HttpParseException("Invalid multipart content disposition");
					name = parameter(value, "name", true);
					filename = parameter(value, "filename", true);
				}
				else
					throw new HttpParseException("Illegal multipart header");
			}
			
			if( name == null )
				throw new HttpParseException("Invalid nameless multipart");
			
			int end = indexOf(data, delimiter, i);
			if( end < 0 )
				throw new HttpParseException("Missing multipart close delimiter");
			
			if( filename != null )
			{
				request.get("files").put(name, Data.map()
					.put("name", fileName(filename))
					.put("mime", mime == null ? "application/octet-stream" : mime)
					.put("content", new String(data, i, end - i, StandardCharsets.ISO_8859_1))
				);
			}
			else
			{
				Charset charset = StandardCharsets.UTF_8;
				String charsetName = mime == null ? null : parameter(mime, "charset");
				if( charsetName != null )
				{
					try { charset = Charset.forName(charsetName); }
					catch(IllegalArgumentException e) { throw new HttpParseException("Unsupported multipart charset"); }
				}
				
				String text = decode(data, i, end - i, charset, "multipart part");
				// a JSON part that does not decode is kept as text, as a JSON body keeps its raw body
				Data json = mime != null && mediaType(mime).equals("application/json") ? decodeJson(text) : null;
				if( json != null )
					request.get("post").put(name, json);
				else
					request.get("post").put(name, text);
			}
			
			i = end + delimiter.length;
		}
	}
	
	private static final byte[] CRLF = { '\r', '\n' };
	
	/**
	 * Decodes a JSON text
	 * @param text the JSON text
	 * @return the decoded value, or null if the decoder refuses the text
	 */
	private static Data decodeJson(String text)
	{
		try { return Json.decode(text); }
		catch(RuntimeException e) { return null; }
	}
	
	/**
	 * Decodes application/x-www-form-urlencoded bytes: {@code +} is a space and the escapes are UTF-8.
	 * Decoded control characters are kept, a form value may hold line breaks.
	 * @param data the raw bytes
	 * @param from the first byte, included
	 * @param to the last byte, excluded
	 * @return the decoded text
	 * @throws HttpParseException if an escape is malformed or the bytes are not valid UTF-8
	 */
	private static String decodeForm(byte[] data, int from, int to) throws HttpParseException
	{
		ByteArrayOutputStream out = new ByteArrayOutputStream(to - from);
		for( int i = from; i < to; i++ )
		{
			byte b = data[i];
			if( b == '+' ) out.write(' ');
			else if( b != '%' ) out.write(b);
			else
			{
				int high = i + 2 < to ? Character.digit(data[i+1], 16) : -1;
				int low = high >= 0 ? Character.digit(data[i+2], 16) : -1;
				if( low < 0 )
					throw new HttpParseException("Malformed escape in form data");
				out.write((high << 4) | low);
				i += 2;
			}
		}
		return decode(out.toByteArray(), 0, out.size(), StandardCharsets.UTF_8, "form data");
	}
	
	/**
	 * Decodes bytes strictly: a malformed or unmappable sequence is refused rather than replaced
	 * @param data the bytes
	 * @param offset the first byte
	 * @param length the number of bytes
	 * @param charset the charset
	 * @param what what is decoded, for the logs
	 * @return the decoded text
	 * @throws HttpParseException if the bytes are not valid in the charset
	 */
	private static String decode(byte[] data, int offset, int length, Charset charset, String what) throws HttpParseException
	{
		try
		{
			return charset.newDecoder()
				.onMalformedInput(CodingErrorAction.REPORT)
				.onUnmappableCharacter(CodingErrorAction.REPORT)
				.decode(ByteBuffer.wrap(data, offset, length))
				.toString();
		}
		catch(CharacterCodingException e)
		{
			throw new HttpParseException("Invalid " + charset.name() + " in " + what);
		}
	}
	
	/**
	 * Returns the media type of a Content-Type, or the disposition type of a Content-Disposition:
	 * the value before its parameters, in lowercase (RFC 9110 sec. 8.3.1)
	 * @param value the header value
	 * @return the media type in lowercase, empty if there is none
	 */
	private static String mediaType(String value)
	{
		int semicolon = value.indexOf(';');
		return (semicolon < 0 ? value : value.substring(0, semicolon)).strip().toLowerCase(Locale.ROOT);
	}
	
	/**
	 * Returns the name of a file part as endpoints receive it: the last segment of the file name the client sent,
	 * after its last {@code /} or {@code \}, as the path information of a file name is not to be used (RFC 7578
	 * sec. 4.2). An empty file name, sent for a file input left empty, stays empty.
	 * @param filename the file name the client sent
	 * @return the name of the file
	 * @throws HttpParseException if the file name holds a control or format character (bidirectional override,
	 * zero-width character), which no valid path holds, or if its last segment is empty, {@code .} or {@code ..}
	 */
	private static String fileName(String filename) throws HttpParseException
	{
		if( filename.isEmpty() ) return filename;
		if( filename.codePoints().anyMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.FORMAT) )
			throw new HttpParseException("Control or format character in a multipart file name");
		String last = filename.substring(Math.max(filename.lastIndexOf('/'), filename.lastIndexOf('\\')) + 1);
		if( last.isEmpty() || last.equals(".") || last.equals("..") )
			throw new HttpParseException("Multipart file name without a file");
		return last;
	}
	
	/**
	 * The escapes browsers write in the quoted parameters of a form part, with the characters they stand for
	 */
	private static final Pattern FORM_ESCAPES = Pattern.compile("%(22|0[aAdD])");
	private static final Map<String, String> FORM_CHARACTERS = Map.of("%22", "\"", "%0A", "\n", "%0D", "\r");
	
	/**
	 * Returns a parameter of a header value (RFC 9110 sec. 5.6.6): the parameters follow the first {@code ;},
	 * their names are case-insensitive and their values are a token or a quoted string, which may hold a {@code ;}.
	 * A value that is not quoted and is not a token makes the header malformed, wherever it stands in the header.
	 * @param value the header value
	 * @param name the parameter name
	 * @return the first value of the parameter, unquoted, or null if it is absent
	 * @throws HttpParseException if the parameters are malformed
	 */
	private static String parameter(String value, String name) throws HttpParseException
	{
		return parameter(value, name, false);
	}
	
	/**
	 * Returns a parameter of a header value, as {@link #parameter(String, String)} does, or as browsers encode the
	 * {@code Content-Disposition} of a form part (WHATWG multipart/form-data encoding): a quoted string holds no
	 * escape, a backslash is a plain character, and the {@code %22}, {@code %0D} and {@code %0A} a browser writes
	 * for {@code "}, CR and LF are decoded.
	 * @param value the header value
	 * @param name the parameter name
	 * @param form whether the value is read as browsers encode a form part
	 * @return the first value of the parameter, unquoted, or null if it is absent
	 * @throws HttpParseException if the parameters are malformed
	 */
	private static String parameter(String value, String name, boolean form) throws HttpParseException
	{
		String found = null;
		int i = value.indexOf(';');
		while( i >= 0 && i < value.length() )
		{
			// i is on a ';': skip it and the whitespace, an empty parameter carries nothing
			i++;
			while( i < value.length() && (value.charAt(i) == ' ' || value.charAt(i) == '\t') ) i++;
			if( i == value.length() ) break;
			if( value.charAt(i) == ';' ) continue;
			
			int equal = value.indexOf('=', i);
			if( equal < 0 )
				throw new HttpParseException("Malformed header parameter");
			String key = value.substring(i, equal).strip();
			i = equal + 1;
			
			String v;
			if( i < value.length() && value.charAt(i) == '"' )
			{
				StringBuilder quoted = new StringBuilder();
				for( i++; i < value.length() && value.charAt(i) != '"'; i++ )
				{
					if( value.charAt(i) == '\\' && !form ) i++;
					if( i < value.length() ) quoted.append(value.charAt(i));
				}
				if( i >= value.length() )
					throw new HttpParseException("Unterminated quoted header parameter");
				v = form ? FORM_ESCAPES.matcher(quoted).replaceAll(m -> FORM_CHARACTERS.get(m.group().toUpperCase(Locale.ROOT))) : quoted.toString();
				i++;
				while( i < value.length() && (value.charAt(i) == ' ' || value.charAt(i) == '\t') ) i++;
				if( i < value.length() && value.charAt(i) != ';' )
					throw new HttpParseException("Malformed header parameter");
			}
			else
			{
				int semicolon = value.indexOf(';', i);
				v = value.substring(i, semicolon < 0 ? value.length() : semicolon).strip();
				i = semicolon < 0 ? value.length() : semicolon;
				// a value that is not quoted is a token (RFC 9110 sec. 5.6.6)
				if( !isToken(v) )
					throw new HttpParseException("Malformed header parameter");
			}
			
			// every parameter is read, so that a malformed one is refused wherever it stands
			if( found == null && key.equalsIgnoreCase(name) ) found = v;
		}
		return found;
	}
	
	/**
	 * Finds the bytes of the needle in the haystack
	 * @param haystack the bytes to search
	 * @param needle the bytes to find
	 * @param from the first haystack index to search
	 * @return the index of the needle, or -1 if it is not found
	 */
	private static int indexOf(byte[] haystack, byte[] needle, int from)
	{
		outer:
		for( int i = from; i <= haystack.length - needle.length; i++ )
		{
			for( int j = 0; j < needle.length; j++ )
				if( haystack[i + j] != needle[j] )
					continue outer;
			return i;
		}
		return -1;
	}
	
	/**
	 * Checks and normalises the request-target (RFC 9112 sec. 3.2): the origin-form is kept, the absolute-form
	 * for http and https is split into its authority and path before any decoding (RFC 3986 sec. 3), its authority
	 * replaces Host, and the asterisk-form is for OPTIONS only. Any other form is refused.
	 * @param target the raw request-target, without its query
	 * @param state the current parsing state
	 * @return the decoded path without dot-segments, or {@code *}
	 * @throws HttpParseException if the request-target is not one of the accepted forms or does not decode
	 */
	private static String parseTarget(String target, State state) throws HttpParseException
	{
		if( target.equals("*") )
		{
			if( !state.request.asString("method").equals("OPTIONS") )
				throw new HttpParseException("Asterisk-form without OPTIONS");
			return target;
		}
		
		if( target.charAt(0) != '/' )
		{
			// the scheme is case-insensitive (RFC 3986 sec. 3.1)
			int start = target.regionMatches(true, 0, "http://", 0, 7) ? 7 : target.regionMatches(true, 0, "https://", 0, 8) ? 8 : -1;
			if( start < 0 )
				throw new HttpParseException("Invalid request-target");
			int end = target.indexOf('/', start);
			if( end < 0 ) end = target.length();
			
			// RFC 9110 sec. 4.2.1 and 4.2.4: an http URI has a host and no userinfo
			state.authority = target.substring(start, end);
			if( state.authority.isEmpty() || state.authority.indexOf('@') >= 0 )
				throw new HttpParseException("Invalid authority");
			
			// RFC 9112 sec. 3.2.1: an empty path is /
			target = end < target.length() ? target.substring(end) : "/";
		}
		
		if( target.indexOf('%') >= 0 )
			target = decodePath(target);
		return HttpResponse.normalizePath(target);
	}
	
	/**
	 * Decodes a query name or value as application/x-www-form-urlencoded
	 * @param value the raw ASCII name or value
	 * @return the decoded name or value
	 * @throws HttpParseException if an escape is malformed or the bytes are not valid UTF-8
	 */
	private static String decodeQuery(String value) throws HttpParseException
	{
		byte[] raw = value.getBytes(StandardCharsets.US_ASCII);
		return decodeForm(raw, 0, raw.length);
	}
	
	/**
	 * Percent-decodes the path as UTF-8 (RFC 3986 sec. 2.1). A {@code +} is a literal plus. An encoded slash
	 * and an encoded percent stay encoded, as {@code %2F} and {@code %25}: they are the only escapes left in
	 * the decoded path, so a {@code %2F} never splits a segment and cannot be confused with a decoded
	 * {@code %252F}.
	 * @param path the raw ASCII path
	 * @return the decoded path
	 * @throws HttpParseException if an escape is malformed, if the bytes are not valid UTF-8, or if the path
	 * decodes to a backslash, a control character or a format character
	 */
	private static String decodePath(String path) throws HttpParseException
	{
		ByteArrayOutputStream out = new ByteArrayOutputStream(path.length());
		for( int i = 0; i < path.length(); i++ )
		{
			char c = path.charAt(i);
			if( c != '%' )
			{
				out.write(c);
				continue;
			}
			
			int high = i + 2 < path.length() ? Character.digit(path.charAt(i+1), 16) : -1;
			int low = high >= 0 ? Character.digit(path.charAt(i+2), 16) : -1;
			if( low < 0 )
				throw new HttpParseException("Malformed escape in URI");
			
			int value = (high << 4) | low;
			if( value == '\\' )
				throw new HttpParseException("Backslash in URI");
			
			if( value == '/' ) out.write("%2F".getBytes(StandardCharsets.US_ASCII), 0, 3);
			else if( value == '%' ) out.write("%25".getBytes(StandardCharsets.US_ASCII), 0, 3);
			else out.write(value);
			i += 2;
		}
		
		String decoded = decode(out.toByteArray(), 0, out.size(), StandardCharsets.UTF_8, "URI");
		// a control character, or an invisible format character (bidirectional override, zero-width character)
		// that makes a path display differently from what it is, is refused
		for( int i = 0; i < decoded.length(); i = decoded.offsetByCodePoints(i, 1) )
		{
			int c = decoded.codePointAt(i);
			if( Character.isISOControl(c) || Character.getType(c) == Character.FORMAT )
				throw new HttpParseException("Control or format character in URI");
		}
		return decoded;
	}
	
	/**
	 * Checks that the value is a token (RFC 9110 sec. 5.6.2): one or more tchar, which are
	 * ASCII letters, digits and {@code !#$%&'*+-.^_`|~}
	 * @param value the value to check
	 * @return true if the value is a token
	 */
	private static boolean isToken(String value)
	{
		if( value.isEmpty() ) return false;
		for( int i = 0; i < value.length(); i++ )
		{
			char c = value.charAt(i);
			if( (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') ) continue;
			if( "!#$%&'*+-.^_`|~".indexOf(c) < 0 ) return false;
		}
		return true;
	}
}
