package aeonics.http;

import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.function.Supplier;

import aeonics.data.Data;
import aeonics.entity.Message;
import aeonics.entity.Registry;
import aeonics.entity.Step.Origin;
import aeonics.entity.security.Token;
import aeonics.entity.security.User;
import aeonics.http.protocol.Http1;
import aeonics.http.protocol.HttpProtocol;
import aeonics.manager.Lifecycle;
import aeonics.manager.Logger;
import aeonics.manager.Manager;
import aeonics.manager.Network;
import aeonics.manager.Scheduler;
import aeonics.manager.Network.SecurityOptions;
import aeonics.manager.Security;
import aeonics.manager.Snapshot;
import aeonics.template.Channel;
import aeonics.template.Parameter;
import aeonics.util.Callback;

public class HttpServer extends Origin
{
	private static class Type extends Origin.NetworkServer
	{
		@Override
		public Network.Server connect() throws Exception
		{
			Data crt = valueOf("certificate");
			Data key = valueOf("key");
			
			Network.Server server = null;
			if( crt.isEmpty() )
				server = Manager.of(Network.class).server(valueOf("address").asString(), valueOf("port").asInt());
			else
			{
				server = Manager.of(Network.class).server(valueOf("address").asString(), valueOf("port").asInt(), new SecurityOptions()
					.withAlpn(Arrays.asList("http/1.1","http/1.0"))
					.withServerCertificate(crt.asString(), key.asString(), null));
				
				if( !crt.asString().startsWith("-----BEGIN ") || !key.asString().startsWith("-----BEGIN ") )
				{
					// each server removes its own renewal cron when it closes; the registry only removes a cron once its internal flag is cleared
					final Scheduler.Cron.Type renewal = Manager.of(Scheduler.class).every(this::checkServerCertificate, 1, ChronoUnit.DAYS);
					server.onClose().then(Callback.once(() -> { renewal.internal(false); Registry.of(Scheduler.Cron.class).remove(renewal); }));
				}
			}
			final boolean tls = server.isSecure();
			
			server.onAccept().then((connection, self) -> accept(connection, tls));
			
			return server;
		}
		
		/**
		 * Hands an accepted connection to the protocol its client negotiated: HTTP/1, when none is negotiated or
		 * HTTP/1.1 or HTTP/1.0 is. A connection whose protocol is not supported is closed.
		 * @param connection the accepted connection
		 * @param tls whether the connection is secure
		 */
		private void accept(Network.Connection connection, boolean tls)
		{
			HttpProtocol p = null;
			if( connection.alpn().isEmpty() || connection.alpn().equals("http/1.1") || connection.alpn().equals("http/1.0") )
				p = new Http1(connection);
			
			if( p == null )
			{
				try { connection.close(); } catch(Exception e) { /* ignore */ }
				Manager.of(Logger.class).warning(HttpServer.class, "Unsupported protocol version: {}", connection.alpn());
				return;
			}
			
			p.onRequest().then((m, protocol) -> handle(m, protocol, tls));
		}
		
		/**
		 * Handles a request read by a protocol: an authorized request is sent to the flow, a refused one is answered
		 * 401 or 403, and a request that cannot reach the flow is answered with a bare 500 and its connection closed.
		 * A CORS preflight is sent to the flow without being authorized: a browser never sends credentials with it
		 * (Fetch standard), so authorizing it would refuse every cross-origin call to a guarded path. The flow is
		 * expected to answer it before any endpoint.
		 * @param m the request
		 * @param protocol the protocol that read it
		 * @param tls whether the connection is secure
		 */
		private void handle(Message m, HttpProtocol protocol, boolean tls)
		{
			try
			{
				authenticate(m);
				if( !preflight(m) ) authorize(m);
				m.metadata().put("tls", tls);
				produce(m, "request");
			}
			catch(SecurityException e)
			{
				// a refused request is answered here, as it does not reach the flow: when the refusal cannot be
				// built, the server answers 500; when it cannot be written, the connection is closed
				String answer;
				try { answer = refusal(m); }
				catch(Throwable t) { fail(m, t); return; }
				
				try
				{
					m.connection().write(answer);
					// a refused upgrade, or a connection the request does not keep alive, ends here
					if( closes(m) ) m.connection().close();
					else protocol.responded(m);
				}
				catch(Throwable failed)
				{
					try { m.connection().close(); } catch(Throwable x) { /* ignore */ }
				}
			}
			catch(Throwable t)
			{
				fail(m, t);
			}
		}
		
		/**
		 * Returns whether the request is a CORS preflight: an OPTIONS request with an Origin that names the method of
		 * the request to come
		 * @param request the request
		 * @return true for a CORS preflight
		 */
		private static boolean preflight(Message request)
		{
			Data content = request.content();
			if( !content.asString("method").equals("OPTIONS") || !content.isMap("headers") ) return false;
			Data headers = content.get("headers");
			return !headers.isEmpty("origin") && !headers.isEmpty("access-control-request-method");
		}
		
		/**
		 * Returns the answer to a refused request: 401 when it carries no credentials, so the client may authenticate,
		 * 403 when its credentials are not enough. A refused upgrade, or a request that does not keep its connection
		 * alive, closes the connection
		 * @param request the refused request
		 * @return the answer, status line and headers
		 */
		private static String refusal(Message request)
		{
			boolean authenticated = request.content().isMap("headers") && request.content().get("headers").containsKey("authorization");
			String close = closes(request) ? "Connection: close\r\n" : "";
			if( !authenticated )
				return "HTTP/1.1 401 " + HttpResponse.reason(401) + "\r\nWWW-Authenticate: Bearer scope=\"topic http\"\r\n" + close + "Content-Length: 0\r\n\r\n";
			return "HTTP/1.1 403 " + HttpResponse.reason(403) + "\r\n" + close + "Content-Length: 0\r\n\r\n";
		}
		
		/**
		 * Returns whether the connection is closed after a refusal: the request asks for a protocol upgrade, or does
		 * not keep its connection alive
		 * @param request the request
		 * @return true if the connection is closed after the refusal
		 */
		private static boolean closes(Message request)
		{
			boolean upgrade = request.content().isMap("headers") && !request.content().get("headers").isEmpty("upgrade");
			return upgrade || !HttpResponse.persistent(request.content());
		}
		
		/**
		 * Answers a request that could not reach the flow with a bare 500 and closes the connection, in an unknown state
		 * @param request the request
		 * @param t the failure
		 */
		private static void fail(Message request, Throwable t)
		{
			Manager.of(Logger.class).warning(HttpServer.class, t);
			try { request.connection().write("HTTP/1.1 500 " + HttpResponse.reason(500) + "\r\nConnection: close\r\nContent-Length: 0\r\n\r\n"); }
			catch(Throwable x) { /* ignore */ }
			try { request.connection().close(); } catch(Throwable x) { /* ignore */ }
		}
		
		private void checkServerCertificate(ZonedDateTime now)
		{
			Network.Server server = server();
			if( server == null || server.security() == null || server.security().serverCertificate() == null ) return;
			
			Data crt = valueOf("certificate");
			Data key = valueOf("key");
			if( crt.isEmpty() || crt.asString().startsWith("-----BEGIN ") || key.asString().startsWith("-----BEGIN ") ) return;
			
			try
			{
				if( !SecurityOptions.certificate(crt.asString()).equals(server.security().serverCertificate().a) )
				{
					server.security().withServerCertificate(crt.asString(), key.asString(), null);
					Manager.of(Logger.class).info(HttpServer.class, "Certificate renewed");
				}
			}
			catch(Exception e)
			{
				Manager.of(Logger.class).warning(HttpServer.class, "Certificate renewal check failed", e);
			}
		}
		
		/**
		 * Lazy token authentication.
		 * If a valid token with scope "http" is provided, the user is bound to the request.
		 * Otherwise, no error is thrown an the anonymous user is used.
		 * 
		 * The message metadata "token" property will contain the token (if any).
		 * 
		 * @param request the input request
		 */
		private void authenticate(Message request)
		{
			User.Type current = User.ANONYMOUS;
			if( request.content().get("headers").containsKey("authorization") )
			{
				String auth = request.content().get("headers").asString("authorization");
				if( auth.startsWith("Bearer ") )
				{
					Token token = Manager.of(Security.class).authenticate(auth.substring(7), true);
					if( token != null && token.isValid() && token.inScope("http") )
					{
						current = token.user();
						if( current == null ) current = User.ANONYMOUS;
						else request.metadata().put("token", token);
					}
				}
			}
			request.user(current.id());
		}
		
		/**
		 * Delegate the security check to pre-authorize the request.
		 * 
		 * @param request the input request
		 */
		private void authorize(Message request)
		{
			User.Type user = Registry.of(User.class).get(request.user());
			if( !Manager.of(Security.class).granted(
				user, 
				"http", 
				Data.map().put("method", request.content().asString("method"))
						  .put("path", request.content().asString("path"))) )
			{
				// the refusals of anonymous callers are not logged: they are the noise of every public server
				if( user != null && user != User.ANONYMOUS )
					Manager.of(Logger.class).audit(Security.class, "Access to {} {} refused for {}", request.content().asString("method"), request.content().asString("path"), user.name());
				throw new SecurityException("Access denied");
			}
		}
	}

	@Override
	protected Class<? extends HttpServer.Type> defaultTarget() { return HttpServer.Type.class; }
	@Override
	protected Supplier<? extends HttpServer.Type> defaultCreator() { return HttpServer.Type::new; }

	@Override
	public Origin.Template template()
	{
		return super.template()
			.output(new Channel("request")
				.summary("Http requests")
				.description("This channel emits http requests that have been received from the network."))
			.summary("HTTP Server")
			.description("This data origin element acts as an HTTP server. It needs to be connected to a Router to process the requests and then send the reply to the message linked connection. "
				+ "Every request is authorized by the http policies before it reaches the flow, except a CORS preflight (an OPTIONS request with Origin and Access-Control-Request-Method), which browsers send without credentials: "
				+ "the flow must answer it before any endpoint, typically with the OPTIONS method filter, and no endpoint should serve the OPTIONS method on a guarded path.")
			.add(new Parameter("port")
				.summary("Port")
				.description("The port number to listen on.")
				.rule(Parameter.Rule.DIGIT)
				.format(Parameter.Format.NUMBER)
				.defaultValue(80))
			.add(new Parameter("address")
				.summary("Address")
				.description("The ip address binding to listen on.")
				.format(Parameter.Format.TEXT)
				.defaultValue("0.0.0.0"))
			.add(new Parameter("certificate")
				.summary("Certificate")
				.description("The HTTPS full certificate chain to use. Leave this value empty if the connection should use plain HTTP instead of HTTPS.")
				.format(Parameter.Format.TEXT)
				.optional(true))
			.add(new Parameter("key")
				.summary("Private key")
				.description("The private key that matches the HTTPS certificate. Leave this value empty if the connection should use plain HTTP instead of HTTPS.")
				.format(Parameter.Format.TEXT)
				.optional(true))
			.onCreate((data, instance) -> 
			{
				((Origin.Type)instance).stop();
				if( Manager.of(Lifecycle.class).phase() == Lifecycle.Phase.RUN && !Snapshot.isRestoring() )
					((Origin.Type)instance).start(); 
			})
			.onUpdate((data, instance) -> 
			{ 
				((Origin.Type)instance).stop();
				if( Manager.of(Lifecycle.class).phase() == Lifecycle.Phase.RUN && !Snapshot.isRestoring() )
					((Origin.Type)instance).start(); 
			})
		;
	}	
}
