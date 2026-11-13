package aeonics.http.protocol;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import aeonics.entity.Message;
import aeonics.manager.Network;
import aeonics.util.Callback;

/**
 * All protocol handlers should call the {@link #watch(HttpProtocol)} method to maintain hard references to it until the connection is closed.
 * The protocol a connection was last handed to is the one told that a response was written on it.
 */
public interface HttpProtocol
{
	static Map<Network.Connection, HttpProtocol> active = new ConcurrentHashMap<>();
	static void watch(HttpProtocol p)
	{
		Network.Connection c = p.connection();
		active.put(c, p);
		c.onClose().then((x, cnx) -> active.remove(c, p));
		// closed before the close callback was set: it will not be called
		if( !c.active() ) active.remove(c, p);
	}

	/**
	 * Returns the protocol that currently handles the connection
	 * @param connection the connection
	 * @return the protocol, or null if the connection is not handled or is closed
	 */
	static HttpProtocol of(Network.Connection connection)
	{
		return connection == null ? null : active.get(connection);
	}

	public Network.Connection connection();

	public Callback<Message, HttpProtocol> onRequest();

	/**
	 * Signals that the response to the request being processed was written in full on the connection.
	 * A protocol that answers in request order processes the next request only then.
	 * @param response the response written
	 */
	public void responded(Message response);
}
