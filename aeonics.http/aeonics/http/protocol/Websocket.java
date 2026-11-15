package aeonics.http.protocol;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

import aeonics.data.Data;
import aeonics.entity.Message;
import aeonics.manager.Logger;
import aeonics.manager.Manager;
import aeonics.manager.Network;
import aeonics.manager.Timeout;
import aeonics.manager.Timeout.Tracker;
import aeonics.util.Callback;

public class Websocket implements HttpProtocol
{
	private static final int MAX_BODY_SIZE = 5242880; // 5MB
	public static final int OP_CONTINUE = 0;
	public static final int OP_TEXT = 1;
	public static final int OP_BINARY = 2;
	public static final int OP_CLOSE = 8;
	public static final int OP_PING = 9;
	public static final int OP_PONG = 10;
	
	private Network.Connection connection = null;
	public Network.Connection connection() { return connection; }

	private Callback<Message, HttpProtocol> onRequest = new Callback<>(this);
	public Callback<Message, HttpProtocol> onRequest() { return onRequest; }
	
	/**
	 * The upgrade response was written: the connection was paused by the HTTP/1 protocol until then,
	 * the frames that follow are read by this protocol.
	 */
	public void responded(Message response) { connection.resume(); }
	
	private AtomicBoolean busy = new AtomicBoolean(false);
	private State parseState = new State();
	
	public Websocket(Network.Connection connection)
	{
		this.connection = connection;
		HttpProtocol.watch(this);
		
		this.connection.onReady().clear();
		this.connection.onReady().then((_null, c) ->
		{
			// a closed connection is not read any more, even if data was already queued
			while( c.active() && c.hasNext() )
			{
				if( !busy.compareAndSet(false, true) ) return;
				
				try
				{
					for( byte[] data = c.next(); data != null && c.active(); data = c.next() )
					{
						Message m;
						do
						{
							m = parse(data, parseState);
							if( m != null )
							{
								// a handler is called as if asynchronously: it answers its own failures
								m.connection(connection());
								onRequest().trigger(m);
							}
							data = null;
						} while( m != null && c.active() );
					}
				}
				catch(Throwable t)
				{
					// an unexpected failure leaves the connection in an unknown state: it is closed
					Manager.of(Logger.class).warning(Websocket.class, t);
					close(1011);
					return;
				}
				finally
				{
					busy.set(false);
				}
			}
		});
		
		// send PING request every 10s
		Manager.of(Timeout.class).watch(new Tracker<Websocket>("Websocket Pinger", this)
		{
			int count = 0;
			public long delay()
			{
				if( connection == null || !connection.active() ) return -1;
				
				if( count > 0 )
					send(null, OP_PING);
				count++;
				return 10_000;
			}
		});
	}
	
	public static class State
	{
		ByteArrayOutputStream input = new ByteArrayOutputStream();
		ByteArrayOutputStream payload = new ByteArrayOutputStream();
		
		/** the opcode of the data message being reassembled from fragments, 0 when none */
		int OPCODE = 0;
		
		public void reset()
		{
			OPCODE = 0;
			payload.reset();
		}
		public State() { reset(); }
	}
	
	public static class WebsocketParseException extends Exception
	{
		public WebsocketParseException(String s, int status)
		{
			super(s);
			this.status = status;
		}
		private int status = 1002;
		public int status() { return status; }
	}
	
	/**
	 * Attempts to parse the input request
	 * @param data some fragment of data, it may be a partial request fragment
	 * @param state the current parsing state
	 * @return a populated message if the request is complete, or null if more data is needed
	 * @throws WebsocketParseException if an invalid request is encountered
	 */
	public Message parse(final byte[] data, final State state) throws WebsocketParseException
	{
		if( data != null && data.length > 0 )
			state.input.writeBytes(data);
		
		try
		{
			do
			{
				// nothing is processed once the connection is closed, by a CLOSE frame or an error
				if( !connection.active() ) return null;
				if( _1_parseFrame(state) )
				{
					byte[] payload = state.payload.toByteArray();
					boolean binary = state.OPCODE == OP_BINARY;
					state.reset();
					
					if( payload.length > 0 )
					{
						// the message is handed over as it arrived, one char per octet: its consumer decodes it
						Message m = new Message("websocket");
						m.content(Data.of(new String(payload, StandardCharsets.ISO_8859_1)));
						m.metadata().put("binary", binary);
						return m;
					}
				}
			} while( true );
		}
		catch(Incomplete i) { /* normal */ }
		catch(WebsocketParseException w)
		{
			Manager.of(Logger.class).finest(Websocket.class, w.getMessage());
			close(w.status());
		}
		return null;
	}
	
	/**
	 * Attempts to parse a frame.
	 * If the frame is a control frame, it is handled immediately, but parsing continues.
	 * @param state the internal state
	 * @return true if a successful DATA frame was parsed
	 */
	private boolean _1_parseFrame(final State state) throws WebsocketParseException
	{
		// RFC 6455 sec. 5.2: 2 header octets, an extended length of 0, 2 or 8 octets, a 4 octet masking key
		if( state.input.size() < 2 ) throw new Incomplete();
		
		byte[] data = state.input.toByteArray();
		int index = 0;
		int b = data[index++] & 0xFF;
		int FIN = (b >> 7);
		int OPCODE = (b & 0xF);
		
		// no extension is negotiated: the reserved bits are 0
		if( (b & 0x70) != 0 )
			throw new WebsocketParseException("Reserved bits set", 1002);
		if( (OPCODE >= 3 && OPCODE <= 7) || OPCODE >= 11 )
			throw new WebsocketParseException("Invalid OPCODE", 1002);
		
		b = data[index++] & 0xFF;
		int MASK = (b >> 7);
		if( MASK == 0 )
			throw new WebsocketParseException("Client masking is mandatory", 1002);
		
		long PAYLOAD_LEN = (b & 0x7F);
		if( PAYLOAD_LEN == 126 )
		{
			if( data.length < index + 2 ) throw new Incomplete();
			PAYLOAD_LEN = ((data[index++] & 0xFF) << 8) | (data[index++] & 0xFF);
			// the length is encoded in the minimal number of octets
			if( PAYLOAD_LEN < 126 )
				throw new WebsocketParseException("Length not minimally encoded", 1002);
		}
		else if( PAYLOAD_LEN == 127 )
		{
			if( data.length < index + 8 ) throw new Incomplete();
			PAYLOAD_LEN = 0;
			for( int i = 0; i < 8; i++ )
				PAYLOAD_LEN = (PAYLOAD_LEN << 8) | (data[index++] & 0xFF);
			// the most significant bit is 0, and the length is encoded in the minimal number of octets
			if( PAYLOAD_LEN < 0 )
				throw new WebsocketParseException("Invalid length", 1002);
			if( PAYLOAD_LEN <= 0xFFFF )
				throw new WebsocketParseException("Length not minimally encoded", 1002);
		}
		
		// RFC 6455 sec. 5.5: a control frame is not fragmented and holds at most 125 octets
		if( OPCODE >= OP_CLOSE && (FIN == 0 || PAYLOAD_LEN > 125) )
			throw new WebsocketParseException("Invalid control frame", 1002);
		
		// RFC 6455 sec. 5.4: a continuation belongs to a message in progress, a new data message waits for its end
		if( OPCODE == OP_CONTINUE && state.OPCODE == 0 )
			throw new WebsocketParseException("Continuation without a message", 1002);
		if( (OPCODE == OP_TEXT || OPCODE == OP_BINARY) && state.OPCODE != 0 )
			throw new WebsocketParseException("New message inside a fragmented message", 1002);
		
		if( PAYLOAD_LEN + state.payload.size() > MAX_BODY_SIZE )
			throw new WebsocketParseException("Request too large", 1009);
		
		if( data.length < index + 4 + PAYLOAD_LEN ) throw new Incomplete();
		
		byte[] MASKING_KEY = new byte[] { data[index++], data[index++], data[index++], data[index++] };
		byte[] frame = Arrays.copyOfRange(data, index, (int) (index + PAYLOAD_LEN));
		index = (int) (index + PAYLOAD_LEN);
		
		for( int i = 0; i < frame.length; i++ )
			frame[i] = (byte) ((frame[i] ^ MASKING_KEY[i % 4]) & 0xFF);
		
		// frame complete : put remaining bytes in the input
		state.input.reset();
		if( data.length > index ) state.input.writeBytes(Arrays.copyOfRange(data, index, data.length));
		
		_2_processFrame(FIN, OPCODE, frame, state);
		
		if( OPCODE == OP_TEXT || OPCODE == OP_BINARY ) state.OPCODE = OPCODE;
		if( FIN == 1 && OPCODE <= OP_BINARY )
			return true;
		else
			return false;
	}
	
	/**
	 * Checks whether a status code may be sent in a CLOSE frame (RFC 6455 sec. 7.4): a defined code other than the
	 * ones reserved for local use (1005, 1006, 1015), a code registered with IANA, or a private code
	 * @param code the status code
	 * @return true if the code may be sent
	 */
	private static boolean isCloseCode(int code)
	{
		return (code >= 1000 && code <= 1003) || (code >= 1007 && code <= 1014) || (code >= 3000 && code <= 4999);
	}
	
	private void _2_processFrame(final int FIN, final int OPCODE, final byte[] frame, final State state) throws WebsocketParseException
	{
		switch(OPCODE)
		{
			case 8: // CLOSE
				// RFC 6455 sec. 5.5.1 and 7.4: a body starts with a status code of two octets, the answer repeats it
				if( frame.length == 0 )
				{
					send(null, OP_CLOSE);
					try { this.connection.close(); } catch(Exception e) { /* ignore */ }
				}
				else
				{
					int code = frame.length < 2 ? 0 : ((frame[0] & 0xFF) << 8) | (frame[1] & 0xFF);
					if( !isCloseCode(code) )
						throw new WebsocketParseException("Invalid close status code", 1002);
					close(code);
				}
				break;
			case 9: // PING
				send(frame, OP_PONG);
				break;
			case 10: // PONG
				// nothing to do
				break;
			case 0:
			case 1:
			case 2:
				state.payload.writeBytes(frame);
				break;
			default:
				throw new WebsocketParseException("Invalid OPCODE", 1002);
		}
	}
	
	public void close(int error)
	{
		if( !connection.active() ) return;
		send(new byte[] { (byte) (error >> 8), (byte) (error & 0xFF) }, OP_CLOSE);
		try { this.connection.close(); } catch(Exception e) { /* ignore */ }
	}
	
	public synchronized void send(byte[] payload, int OPCODE)
	{
		try( ByteArrayOutputStream o = new ByteArrayOutputStream() )
		{
			if( payload == null || payload.length == 0 )
			{
				int b = 0x80 | (OPCODE & 0xF);
				o.write(b);
				o.write(0);
				this.connection.write(o.toByteArray());
				return;
			}
				
			int maxSendSize =  524288; // 512KB
			
			for( int start = 0; start < payload.length; start += maxSendSize )
			{
				// FIN
				int b = 0;
				if( start + maxSendSize >= payload.length )
					b = 0x80;
				
				// OPCODE
				if( start == 0 )
					b |= (OPCODE & 0xF);
				
				o.write(b);
				
				// PAYLOAD LENGTH
				b = payload.length - start;
				if( b > maxSendSize ) b = maxSendSize;
				if( b <= 125 ) o.write(b);
				else if( b <= 0xFFFF )
				{
					o.write(0x7E);
					o.write((b >> 8) & 0xFF);
					o.write(b & 0xFF);
				}
				else
				{
					o.write(0x7F);
					o.write(0);
					o.write(0);
					o.write(0);
					o.write(0);
					o.write((b >> 24) & 0xFF);
					o.write((b >> 16) & 0xFF);
					o.write((b >> 8) & 0xFF);
					o.write(b & 0xFF);
				}
				
				// PAYLOAD
				o.write(payload, start, b);
				this.connection.write(o.toByteArray());
				o.reset();
			}
		}
		catch(Exception e)
		{
			Manager.of(Logger.class).finest(Websocket.class, e);
			try { this.connection.close(); } catch(Exception x) { /* ignore */ }
		}
	}
}
