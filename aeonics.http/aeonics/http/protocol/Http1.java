package aeonics.http.protocol;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

import aeonics.data.Data;
import aeonics.entity.Message;
import aeonics.http.HttpResponse;
import aeonics.http.HttpServer;
import aeonics.manager.Logger;
import aeonics.manager.Manager;
import aeonics.manager.Network;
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
	
	public Http1(Network.Connection connection)
	{
		this.connection = connection;
		HttpProtocol.watch(this);
		
		this.connection.onReady().then((_null, c) ->
		{
			while( c.hasNext() )
			{
		         if (!busy.compareAndSet(false, true)) return;
		         
		         try
		         {
					for( byte[] data = c.next(); data != null; data = c.next() )
					{
						do
						{
							Message m = parse(data, parseState);
							if( m != null )
							{
								m.connection(connection());
								onRequest().trigger(m);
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
		         }
		         finally
		         { 
		             busy.set(false);
		         }
		     }
		});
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
					if( state.i == state.mark ) state.lastName = ""; // empty parameter name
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
		
		// the version and its CRLF are part of the request-line size
		state.uriSize += 10;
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
		// the body is complete: a client that did not wait needs no go-ahead
		state.expectContinue = false;
		// from here on, the entire body is stored in state.partial
		
		// =====================
		// ATTEMPT TO PARSE BODY
		// =====================
		
		String contentType = state.request.get("headers").asString("content-type");
		data = state.partial.toByteArray();
		state.partial.reset();
		
		if( contentType.startsWith("application/x-www-form-urlencoded") )
		{
			decodeUrlencodedBody(data, state.request);
		}
		else if( contentType.startsWith("application/json") )
		{
			Data post = Json.decode(new String(data, StandardCharsets.UTF_8));
			if( post.isMap() )
				state.request.put("post", post);
			state.request.put("body", new String(data, StandardCharsets.ISO_8859_1));
		}
		else if( contentType.startsWith("multipart/form-data;") )
		{
			decodeMultipartBody(data, state.request, contentType);
		}
		else if( contentType.isEmpty() )
		{
			// check if this is not x-www-form-urlencoded anyway
			boolean amp = false, equal = false;
			for( byte b : data )
			{
				if( b == '&' ) { amp = true; if( equal ) break; }
				else if( b == '=' )  { equal = true; if( amp ) break; }
			}
			
			if( amp && equal )
				decodeUrlencodedBody(data, state.request);
			else
				state.request.put("body", new String(data, StandardCharsets.ISO_8859_1));
		}
		else
			state.request.put("body", new String(data, StandardCharsets.ISO_8859_1));
		
		state.mode = Mode.MODE_8_COMPLETE;
	}
	
	private static void decodeUrlencodedBody(byte[] data, Data request) throws HttpParseException
	{
		boolean isEncoded = false, isKey = true;
		byte b = 0;
		String key = null;
		int i = 0, mark = 0;
		for( ; i < data.length; i++)
		{
			b = data[i];
			if( b == '%' || b == '+' ) isEncoded = true;
			else if( b == '=' )
			{
				if( !isKey )
					throw new HttpParseException("Illegal character in urlencoded body value");
				
				key = new String(data, mark, i - mark, StandardCharsets.US_ASCII);
				if( isEncoded )
				{
					key = java.net.URLDecoder.decode(key, StandardCharsets.UTF_8);
					isEncoded = false;
				}
				
				mark = i+1;
				isKey = false;
			}
			else if( b == '&' )
			{
				if( isKey ) // name without value
				{
					key = new String(data, mark, i - mark, StandardCharsets.US_ASCII);
					if( isEncoded )
					{
						key = java.net.URLDecoder.decode(key, StandardCharsets.UTF_8);
						isEncoded = false;
					}
					
					request.get("post").put(key, Data.empty());
					key = null;
					mark = i+1;
				}
				else
				{
					String value = new String(data, mark, i - mark, StandardCharsets.US_ASCII);
					
					if( isEncoded )
					{
						value = java.net.URLDecoder.decode(value, StandardCharsets.UTF_8);
						isEncoded = false;
					}
					
					request.get("post").put(key, value);
					
					key = null;
					mark = i+1;
					isKey = true;
				}
			}
		}
		
		if( isKey )
		{
			key = new String(data, mark, i - mark, StandardCharsets.US_ASCII);
			if( isEncoded )
				key = java.net.URLDecoder.decode(key, StandardCharsets.UTF_8);
			
			request.get("post").put(key, Data.empty());
		}
		else
		{
			String value = new String(data, mark, i - mark, StandardCharsets.US_ASCII);
			if( isEncoded )
				value = java.net.URLDecoder.decode(value, StandardCharsets.UTF_8);
			
			request.get("post").put(key, value);
		}
	}
	
	private static void decodeMultipartBody(byte[] data, Data request, String contentType) throws HttpParseException
	{
		String boundary = contentType.substring(contentType.indexOf('=')+1, contentType.length());
		boundary = StringUtils.trim(boundary, ' ', '"');
		
		if( boundary.length() < 1 || boundary.length() > 69 || data.length < boundary.length()+4 )
			throw new HttpParseException("Invalid multipart boundary");
		
		byte[] bboundary = ("--"+boundary).getBytes(StandardCharsets.US_ASCII);
		Mode mode = Mode.MODE_6_HEADER_NAME;
		int i = 0, mark = 0;
		String name = null;
		String filename = null;
		String mime = null;
		String header = null;
		
		// skip preamble
		for( ; i < data.length-bboundary.length; i++ )
		{
			if( isAt(data, bboundary, i) )
				break;
		}
		mark = i;
		
		byte b = 0;
		for( ; i < data.length-2; i++ )
		{
			b = data[i];
			if( b == '-' )
			{
				if( isAt(data, bboundary, i) )
				{
					i += bboundary.length;
				
					// end of multipart, return
					boolean end = (data[i] == '-' && data[i+1] == '-' );
				
					if( !end && (data[i] != '\r' || data[++i] != '\n') )
						throw new HttpParseException("Malformed multipart line ending");
					
					if( mode == Mode.MODE_7_BODY )
					{
						// end of previous part
						if( filename != null )
						{
							if( mime == null ) mime = "application/octet-stream";
							request.get("files").put(name, Data.map()
								.put("name", filename)
								.put("mime", mime)
								.put("content", new String(data, mark, i - mark - bboundary.length - (end?2:3), StandardCharsets.ISO_8859_1))
							);
						}
						else if( mime != null && mime.equals("application/json") )
							request.get("post").put(name, Json.decode(new String(data, mark, i - mark - bboundary.length - (end?2:3), StandardCharsets.ISO_8859_1)));
						else
							request.get("post").put(name, new String(data, mark, i - mark - bboundary.length - (end?2:3), StandardCharsets.ISO_8859_1));
						
						name = null;
						filename = null;
						mime = null;
						
						if( end ) return;
					}
					else if( end && mode == Mode.MODE_6_HEADER_NAME )
					{
						// no data: only the terminating boundary
						return;
					}
					else if( end ) throw new HttpParseException("Premature end of multipart");
						
					mode = Mode.MODE_6_HEADER_NAME;
					mark = i+1;
				}
			}
			else if( b == ':' && mode == Mode.MODE_6_HEADER_NAME )
			{
				header = new String(data, mark, i - mark, StandardCharsets.US_ASCII).toLowerCase();
				
				if( !header.equals("content-disposition") && !header.equals("content-type") )
					throw new HttpParseException("Illegal multipart header");
					
				mark = i+1;
				mode = Mode.MODE_6_HEADER_VALUE;
			}
			else if( b == '\r' && mode == Mode.MODE_6_HEADER_VALUE )
			{
				if( data[++i] != '\n' ) throw new HttpParseException("Malformed multipart header line ending");
				
				String value = new String(data, mark, i - mark - 1, StandardCharsets.ISO_8859_1);
				
				if( header.equals("content-type") ) mime = value.strip();
				else // content-disposition
				{
					// empty parameters (";;") carry nothing and are skipped
					String[] parts = Arrays.stream(StringUtils.split(value, ";")).filter((p) -> !p.isBlank()).toArray(String[]::new);
					if( parts.length < 2 || !parts[0].strip().equalsIgnoreCase("form-data") )
						throw new HttpParseException("Invalid multipart content disposition");
					
					// This is not totally correct parsing. It could lead to improper values if the header is malformed or contains weird values.
					// In such cases we dont really care, at worst it will not yield the proper intent which is as bad as the fact that the request is malformed.
					// There is no vulnerability possible here because any valid parsing could contain the same values as this laxist parsing anyway.
					
					if( parts[1].trim().toLowerCase().startsWith("name") ) name = StringUtils.trim(parts[1].trim().substring(4), ' ', '=', '"');
					else if( parts[1].trim().toLowerCase().startsWith("filename") ) filename = StringUtils.trim(parts[1].trim().substring(8), ' ', '=', '"', '*');
					if( parts.length > 2 && parts[2].trim().toLowerCase().startsWith("name") ) name = StringUtils.trim(parts[2].trim().substring(4), ' ', '=', '"');
					else if( parts.length > 2 && parts[2].trim().toLowerCase().startsWith("filename") ) filename = StringUtils.trim(parts[2].trim().substring(8), ' ', '=', '"', '*');
					
					if( name == null ) throw new HttpParseException("Invalid nameless multipart");
				}
				
				mark = i+1;
				mode = Mode.MODE_6_HEADER_NAME;
			}
			else if( b == '\r' && mode == Mode.MODE_6_HEADER_NAME )
			{
				if( data[++i] != '\n' ) throw new HttpParseException("Malformed multipart header line ending");
				if( data.length < (i+2+bboundary.length) ) 
					throw new HttpParseException("Malformed multipart body");
				mark = i+1;
				mode = Mode.MODE_7_BODY;
			}
		}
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
		return removeDotSegments(target);
	}
	
	/**
	 * Decodes a query name or value as application/x-www-form-urlencoded in UTF-8
	 * @param value the raw name or value
	 * @return the decoded name or value
	 * @throws HttpParseException if an escape is malformed
	 */
	private static String decodeQuery(String value) throws HttpParseException
	{
		try { return java.net.URLDecoder.decode(value, StandardCharsets.UTF_8); }
		catch(IllegalArgumentException e) { throw new HttpParseException("Malformed escape in Query String"); }
	}
	
	/**
	 * Percent-decodes the path as UTF-8 (RFC 3986 sec. 2.1). A {@code +} is a literal plus. An encoded slash
	 * and an encoded percent stay encoded, as {@code %2F} and {@code %25}: they are the only escapes left in
	 * the decoded path, so a {@code %2F} never splits a segment and cannot be confused with a decoded
	 * {@code %252F}.
	 * @param path the raw ASCII path
	 * @return the decoded path
	 * @throws HttpParseException if an escape is malformed, if the bytes are not valid UTF-8, or if the path
	 * decodes to a backslash or a control character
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
		
		String decoded;
		try
		{
			decoded = StandardCharsets.UTF_8.newDecoder()
				.onMalformedInput(CodingErrorAction.REPORT)
				.onUnmappableCharacter(CodingErrorAction.REPORT)
				.decode(ByteBuffer.wrap(out.toByteArray()))
				.toString();
		}
		catch(CharacterCodingException e)
		{
			throw new HttpParseException("Invalid UTF-8 in URI");
		}
		
		for( int i = 0; i < decoded.length(); i++ )
			if( Character.isISOControl(decoded.charAt(i)) )
				throw new HttpParseException("Control character in URI");
		return decoded;
	}
	
	/**
	 * Removes the dot-segments of a decoded path (RFC 3986 sec. 5.2.4): a path that starts with {@code /}
	 * comes out without any {@code .} or {@code ..} segment and a {@code ..} never goes above the root.
	 * A path that does not start with {@code /} (an asterisk) is returned unchanged.
	 * @param path the decoded path
	 * @return the path without {@code .} and {@code ..} segments when it starts with {@code /}
	 */
	private static String removeDotSegments(String path)
	{
		if( !path.startsWith("/") || path.indexOf('.') < 0 ) return path;
		
		StringBuilder out = new StringBuilder();
		boolean dot = false;
		for( String segment : path.substring(1).split("/", -1) )
		{
			dot = segment.equals(".") || segment.equals("..");
			if( segment.equals("..") ) out.setLength(Math.max(0, out.lastIndexOf("/")));
			else if( !dot ) out.append('/').append(segment);
		}
		
		// a final dot-segment leaves a trailing slash: /a/b/.. is /a/
		if( dot || out.length() == 0 ) out.append('/');
		return out.toString();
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
	
	private static boolean isAt(byte[] data, byte[] boundary, int i)
	{
		if( data.length-i < (boundary.length + 2)) return false;
		for( int j = 0; j < boundary.length; i++, j++)
			if( data[i] != boundary[j] ) 
				return false;
		return true;
	}
}
