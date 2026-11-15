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
		/** the octets of the frame header read so far: 2 octets, an extended length of 0, 2 or 8 octets, a masking key of 4 */
		final byte[] header = new byte[14];
		int headerSize = 0;
		
		/** whether the header of the current frame is read; its fields follow */
		boolean inFrame = false;
		int FIN = 0;
		int FRAME_OPCODE = 0;
		/** the payload octets of the current frame still to read, and the position of the next one in the masking key */
		long remaining = 0;
		int mask = 0;
		
		/** the payload of the current control frame */
		byte[] control = null;
		int controlSize = 0;
		
		/** the payload of the data message being reassembled, null until an octet of it arrives */
		byte[] payload = null;
		int payloadSize = 0;
		
		/** the opcode of the data message being reassembled from fragments, 0 when none */
		int OPCODE = 0;
		
		/** the octets received and not parsed yet, from their position: the received array itself, never copied */
		byte[] pending = null;
		int position = 0;
		
		public void reset()
		{
			OPCODE = 0;
			payload = null;
			payloadSize = 0;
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
	 * @param data some fragment of data, it may be a partial request fragment, or null to go on with the data
	 * received before. A new fragment replaces what is left of the previous one: call with null until it returns
	 * null before passing the next one
	 * @param state the current parsing state
	 * @return a populated message if the request is complete, or null if more data is needed
	 * @throws WebsocketParseException if an invalid request is encountered
	 */
	public Message parse(final byte[] data, final State state) throws WebsocketParseException
	{
		if( data != null && data.length > 0 )
		{
			state.pending = data;
			state.position = 0;
		}
		
		try
		{
			do
			{
				// nothing is processed once the connection is closed, by a CLOSE frame or an error
				if( !connection.active() ) return released(state);
				if( !state.inFrame && !_1_readHeader(state) ) return released(state);
				if( !_2_readPayload(state) ) return released(state);
				
				state.inFrame = false;
				if( state.FRAME_OPCODE >= OP_CLOSE )
				{
					_3_processControl(state.FRAME_OPCODE, state.control);
					state.control = null;
				}
				else if( state.FIN == 1 )
				{
					// the message is handed over as it arrived, one char per octet: its consumer decodes it
					Message m = new Message("websocket");
					m.content(Data.of(state.payload == null ? "" : new String(state.payload, 0, state.payloadSize, StandardCharsets.ISO_8859_1)));
					m.metadata().put("binary", state.OPCODE == OP_BINARY);
					state.reset();
					return m;
				}
			} while( true );
		}
		catch(WebsocketParseException w)
		{
			Manager.of(Logger.class).finest(Websocket.class, w.getMessage());
			close(w.status());
			// nothing more is read from the connection: nothing is kept for it
			state.reset();
			state.control = null;
			state.pending = null;
		}
		return null;
	}
	
	/**
	 * Lets go of the octets received once they are all read, so that an idle connection holds no received data
	 * @param state the internal state
	 * @return null
	 */
	private static Message released(final State state)
	{
		if( state.pending != null && state.position >= state.pending.length ) state.pending = null;
		return null;
	}
	
	/**
	 * Reads the header of a frame (RFC 6455 sec. 5.2) from the pending octets, and checks it
	 * @param state the internal state
	 * @return true if the header is complete, false if more octets are needed
	 * @throws WebsocketParseException if the header is invalid
	 */
	private boolean _1_readHeader(final State state) throws WebsocketParseException
	{
		while( true )
		{
			// the first two octets, then the extended length, then the masking key: each part is checked once it is in
			int need = 2;
			if( state.headerSize >= 2 )
			{
				int length = keyIndex(state.header);
				need = state.headerSize < length ? length : length + 4;
			}
			if( state.headerSize >= need ) break;
			if( state.pending == null || state.position >= state.pending.length ) return false;
			
			int n = Math.min(need - state.headerSize, state.pending.length - state.position);
			System.arraycopy(state.pending, state.position, state.header, state.headerSize, n);
			state.headerSize += n;
			state.position += n;
			if( state.headerSize == 2 ) checkStart(state.header);
			if( state.headerSize >= 2 && state.headerSize == keyIndex(state.header) ) checkLength(state);
		}
		
		int FIN = (state.header[0] & 0xFF) >> 7;
		int OPCODE = state.header[0] & 0xF;
		if( OPCODE == OP_TEXT || OPCODE == OP_BINARY ) state.OPCODE = OPCODE;
		if( OPCODE >= OP_CLOSE )
		{
			state.control = new byte[(int) state.remaining];
			state.controlSize = 0;
		}
		state.FIN = FIN;
		state.FRAME_OPCODE = OPCODE;
		state.mask = 0;
		state.inFrame = true;
		state.headerSize = 0;
		return true;
	}
	
	/**
	 * Reads and checks the payload length of a frame header once its extended length is in, with the rules that
	 * depend on it: the minimal encoding, a control frame neither fragmented nor over 125 octets, a continuation only
	 * inside a message and a new message only after the previous one, and the size limit of a message
	 * @param state the internal state, its header read up to the masking key
	 * @throws WebsocketParseException if the header is invalid
	 */
	private static void checkLength(final State state) throws WebsocketParseException
	{
		byte[] h = state.header;
		int index = 2;
		long PAYLOAD_LEN = (h[1] & 0x7F);
		if( PAYLOAD_LEN == 126 )
		{
			PAYLOAD_LEN = ((h[index++] & 0xFF) << 8) | (h[index++] & 0xFF);
			// the length is encoded in the minimal number of octets
			if( PAYLOAD_LEN < 126 )
				throw new WebsocketParseException("Length not minimally encoded", 1002);
		}
		else if( PAYLOAD_LEN == 127 )
		{
			PAYLOAD_LEN = 0;
			for( int i = 0; i < 8; i++ )
				PAYLOAD_LEN = (PAYLOAD_LEN << 8) | (h[index++] & 0xFF);
			// the most significant bit is 0, and the length is encoded in the minimal number of octets
			if( PAYLOAD_LEN < 0 )
				throw new WebsocketParseException("Invalid length", 1002);
			if( PAYLOAD_LEN <= 0xFFFF )
				throw new WebsocketParseException("Length not minimally encoded", 1002);
		}
		
		int FIN = (h[0] & 0xFF) >> 7;
		int OPCODE = h[0] & 0xF;
		
		// RFC 6455 sec. 5.5: a control frame is not fragmented and holds at most 125 octets
		if( OPCODE >= OP_CLOSE && (FIN == 0 || PAYLOAD_LEN > 125) )
			throw new WebsocketParseException("Invalid control frame", 1002);
		
		// RFC 6455 sec. 5.4: a continuation belongs to a message in progress, a new data message waits for its end
		if( OPCODE == OP_CONTINUE && state.OPCODE == 0 )
			throw new WebsocketParseException("Continuation without a message", 1002);
		if( (OPCODE == OP_TEXT || OPCODE == OP_BINARY) && state.OPCODE != 0 )
			throw new WebsocketParseException("New message inside a fragmented message", 1002);
		
		if( OPCODE < OP_CLOSE && PAYLOAD_LEN > MAX_BODY_SIZE - state.payloadSize )
			throw new WebsocketParseException("Request too large", 1009);
		
		state.remaining = PAYLOAD_LEN;
	}
	
	/**
	 * Checks the first two octets of a frame header: no extension is negotiated, so the reserved bits are 0, the
	 * opcode is defined, and a client frame is masked
	 * @param h the header
	 * @throws WebsocketParseException if the octets are invalid
	 */
	private static void checkStart(byte[] h) throws WebsocketParseException
	{
		int b = h[0] & 0xFF;
		if( (b & 0x70) != 0 )
			throw new WebsocketParseException("Reserved bits set", 1002);
		int OPCODE = b & 0xF;
		if( (OPCODE >= 3 && OPCODE <= 7) || OPCODE >= 11 )
			throw new WebsocketParseException("Invalid OPCODE", 1002);
		if( (h[1] & 0x80) == 0 )
			throw new WebsocketParseException("Client masking is mandatory", 1002);
	}
	
	/**
	 * Reads the payload of the current frame from the pending octets, unmasked into the control frame or into the
	 * data message, which grows by doubling with the octets that arrive: never beyond the end of the last frame of the
	 * message, nor beyond the size limit of a message
	 * @param state the internal state
	 * @return true if the frame is complete, false if more octets are needed
	 */
	private boolean _2_readPayload(final State state)
	{
		while( state.remaining > 0 )
		{
			if( state.pending == null || state.position >= state.pending.length ) return false;
			int n = (int) Math.min(state.remaining, state.pending.length - state.position);
			
			byte[] target;
			int at;
			if( state.FRAME_OPCODE >= OP_CLOSE )
			{
				target = state.control;
				at = state.controlSize;
				state.controlSize += n;
			}
			else
			{
				if( state.payload == null || state.payload.length < state.payloadSize + n )
				{
					long end = state.FIN == 1 ? state.payloadSize + state.remaining : MAX_BODY_SIZE;
					long capacity = Math.max(state.payloadSize + n, state.payload == null ? 4096 : 2L * state.payload.length);
					capacity = Math.min(capacity, end);
					state.payload = state.payload == null ? new byte[(int) capacity] : Arrays.copyOf(state.payload, (int) capacity);
				}
				target = state.payload;
				at = state.payloadSize;
				state.payloadSize += n;
			}
			
			byte[] key = state.header;
			int keyAt = keyIndex(key);
			for( int i = 0; i < n; i++ )
				target[at + i] = (byte) (state.pending[state.position + i] ^ key[keyAt + ((state.mask + i) & 3)]);
			state.mask = (state.mask + n) & 3;
			state.position += n;
			state.remaining -= n;
		}
		return true;
	}
	
	/**
	 * Returns the position of the masking key in a frame header, after the extended length
	 * @param h the header
	 * @return the position of the masking key
	 */
	private static int keyIndex(byte[] h)
	{
		int length = h[1] & 0x7F;
		return 2 + (length == 126 ? 2 : length == 127 ? 8 : 0);
	}
	
	/**
	 * Checks whether a status code may be sent in a CLOSE frame (RFC 6455 sec. 7.4): a defined code other than the
	 * reserved ones (1004, 1005, 1006, 1015), a code registered with IANA, or a private code.
	 * @param code the status code
	 * @return true if the code may be sent
	 */
	private static boolean isCloseCode(int code)
	{
		return (code >= 1000 && code <= 1003) || (code >= 1007 && code <= 1014) || (code >= 3000 && code <= 4999);
	}
	
	private void _3_processControl(final int OPCODE, final byte[] frame) throws WebsocketParseException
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
			default: // PONG: nothing to do
				break;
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
