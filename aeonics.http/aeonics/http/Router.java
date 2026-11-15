package aeonics.http;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Supplier;

import aeonics.data.Data;
import aeonics.entity.Entity;
import aeonics.entity.Message;
import aeonics.entity.Registry;
import aeonics.entity.Step.Action;
import aeonics.manager.Logger;
import aeonics.manager.Manager;
import aeonics.manager.Monitor;
import aeonics.template.Channel;
import aeonics.template.Parameter;
import aeonics.template.Relationship;
import aeonics.util.Functions.Function;
import aeonics.util.Json;
import aeonics.util.StringUtils;
import aeonics.util.Tuples.Tuple;

public class Router extends Action
{
	public static class Type extends Action.Type
	{
		private Function<Message, Data> notFoundHandler = null;
		public Action.Type onNotFound(Function<Message, Data> handler) { notFoundHandler = handler; return this; }
		
		/**
		 * Matches the virtual host against the host name of the Host header (RFC 9110 sec. 7.2):
		 * the port is not part of it and host names compare case-insensitively (RFC 3986 sec. 3.2.2).
		 * Host words are delimited by <code>.</code>. The match is otherwise literal: an IPv6 address matches only
		 * in the same written form.
		 * @param host the Host header value
		 * @return true if the host name matches the virtual host
		 */
		private boolean hostMatches(String host)
		{
			if( host == null ) return false;
			// an IP literal is enclosed in brackets and contains colons, a host name contains none
			int end = host.startsWith("[") ? host.indexOf(']') + 1 : host.indexOf(':');
			if( end > 0 ) host = host.substring(0, end);
			String pattern = valueOf("host").asString();
			return StringUtils.simplePathMatches(pattern == null ? null : pattern.toLowerCase(Locale.ROOT), host.toLowerCase(Locale.ROOT),
				StringUtils.defaultWordWildcards, StringUtils.defaultGlobalWildcards, StringUtils.defaultNegators, hostWordDelimiters);
		}
		
		private static final char[] hostWordDelimiters = new char[] { '.' };
		
		@Override
		public Message process(Message message, String input, String output)
		{
			if( !output.equals("response") )
				return null;
			boolean matches = hostMatches(message.content().get("headers").asString("host"))
				&& StringUtils.simplePathMatches(valueOf("path").asString(), message.content().asString("path"));
			// leave the request to another router unless this one is the sole responder
			if( !matches && !valueOf("strict").asBool() )
				return null;
			
			Data response = null;
			long start = System.nanoTime();
			
			try
			{
				if( !matches ) throw new HttpException(404);
				response = requestFilters(message);
				if( response == null ) response = processRequest(message);
				if( response == null && notFoundHandler != null ) response = notFoundHandler.apply(message);
				if( response == null ) throw new HttpException(404);
			}
			// an Error (a stack overflow in an endpoint, a missing class) is answered as any other failure
			catch(Throwable t)
			{
				response = handleError(t, message);
			}
			
			// every response, short-circuited, error or normal, goes through the response filters
			return finalizeResponse(message, responseFilters(message, dataResponse(response)), start);
		}
		
		private Message finalizeResponse(Message request, Data response, long start)
		{
			Message r = new Message(request.key());
			r.connection(request.connection());
			// the position of the request on its connection: the protocol pairs the response with its request
			if( request.metadata().containsKey("sequence") ) r.metadata().put("sequence", request.metadata().get("sequence"));
			r.user(request.user());
			r.content(dataResponse(response));
			
			Data h = r.content().get("headers");
			// a header set by an endpoint or a filter is found whatever the case of its name
			if( HttpResponse.header(h, "Date").isEmpty() ) h.put("Date", getDate());
			// an upgrade that does not happen ends the connection: neither end assumes anything more from it,
			// and so does an HTTP/1.0 request that does not keep its connection alive
			if( (!request.content().get("headers").isEmpty("upgrade") && r.content().asInt("code") != 101)
				|| !HttpResponse.persistent(request.content()) )
			{
				HttpResponse.removeHeader(h, "Connection");
				h.put("Connection", "close");
			}
			else if( HttpResponse.header(h, "Connection").isEmpty() )
			{
				if( !request.content().get("headers").isEmpty("connection") )
					h.put("Connection", request.content().get("headers").get("connection"));
				else
					h.put("Connection", "keep-alive");
			}
			h.put("Server-Timing", "app;dur=" + ((System.nanoTime() - start)/1000000L));
			
			return r;
		}
		
		private Data dataResponse(Data data)
		{
			if( data == null ) data = Data.empty();
			if( !data.isMap() || !data.asBool("isHttpResponse") )
			{
				data = Data.map().put("isHttpResponse", true).put("body", json(data)).put("mime", "application/json");
			}
			
			if( !data.isNumber("code") ) data.put("code", HttpResponse.status(data));
			if( !data.isMap("headers") ) data.put("headers", Data.map());
			// the mime is the one source of the Content-Type: a Content-Type header, whatever its case, only fills it
			String type = HttpResponse.header(data.get("headers"), "Content-Type");
			if( !type.isEmpty() && data.isEmpty("mime") ) data.put("mime", type);
			HttpResponse.removeHeader(data.get("headers"), "Content-Type");
			if( data.isEmpty("mime") ) data.put("mime", data.isMap("body") || data.isList("body") ? "application/json" : "application/octet-stream");
			if( data.isEmpty("status") ) data.put("status", HttpResponse.reason(data.asInt("code")));
			
			data.put("isHttpResponse", true);
			return data;
		}
		
		/**
		 * Returns the filters of this router: every registered filter when all filters apply, otherwise the
		 * linked filters in list order. A link to a deleted filter is a leftover: it is skipped.
		 * @return the filters
		 */
		private List<Filter.Type> filters()
		{
			List<Filter.Type> filters = new ArrayList<>();
			if( valueOf("allfilters").asBool() )
			{
				for( Filter.Type f : Registry.of(Filter.class) ) filters.add(f);
			}
			else
			{
				for( Tuple<Entity, Data> r : relations("filters") )
					if( r.a != null ) filters.add((Filter.Type) r.a);
			}
			return filters;
		}
		
		/**
		 * Returns a body sent as JSON: a plain value is encoded (a string is quoted, a number or boolean is its
		 * literal), a map or list is sent as its JSON representation, an empty value stays empty
		 * @param body the body
		 * @return the body to send as JSON
		 */
		private static Data json(Data body)
		{
			if( body == null || body.isMap() || body.isList() || body.isEmpty() ) return body;
			return Data.of(Json.encode(body));
		}
		
		private Data requestFilters(Message request) throws Exception
		{
			for( Filter.Type f : filters() )
			{
				try( AutoCloseable a = monitor(f) )
				{
					Data response = f.filter(request);
					if( response != null ) return response;
				}
			}
			return null;
		}
		
		private Data processRequest(Message request) throws Exception
		{
			String method = request.content().asString("method");
			String path = request.content().asString("path");
			
			if( valueOf("allendpoints").asBool() )
			{
				for( Endpoint.Type e : Registry.of(Endpoint.class) )
				{
					if( !e.matchesMethod(method) ) continue;
					if( !e.matchesPath(path) ) continue;
	
					try( AutoCloseable ns = monitor(e) )
					{
						return Objects.requireNonNullElse(e.process(request), Data.empty());
					}
				}
			}
			else
			{
				for( Tuple<Entity, Data> x : relations("endpoints") )
				{
					Endpoint.Type e = (Endpoint.Type) x.a;
					if( e == null ) continue;
					
					if( !e.matchesMethod(method) ) continue;
					if( !e.matchesPath(path) ) continue;
	
					try( AutoCloseable ns = monitor(e) )
					{
						return Objects.requireNonNullElse(e.process(request), Data.empty());
					}
				}
			}
			
			return null;
		}
		
		/**
		 * Runs the response filters once each, in list order (or registry order when all filters apply).
		 * A filter that returns null continues the chain with the response it may have altered. A filter that
		 * returns a response stops the chain: that response is sent. A filter that throws replaces the response
		 * with the error, which goes through the remaining filters.
		 * @param request the request
		 * @param response the response
		 * @return the response to send
		 */
		private Data responseFilters(Message request, Data response)
		{
			for( Filter.Type f : filters() )
			{
				try( AutoCloseable a = monitor(f) )
				{
					Data override = f.filter(request, response);
					if( override != null ) return dataResponse(override);
				}
				catch(Throwable t)
				{
					response = dataResponse(handleError(t, request));
				}
			}
			return response;
		}
		
		/**
		 * Starts the monitoring of an entity. The metrics are optional: without a Monitor manager the request is
		 * still served.
		 * @param entity the filter or endpoint
		 * @return the monitoring scope to close
		 */
		private static AutoCloseable monitor(Entity entity)
		{
			Monitor monitor = Manager.of(Monitor.class);
			return monitor == null ? NO_MONITOR : monitor.ns(entity);
		}
		
		private static final AutoCloseable NO_MONITOR = () -> {};
		
		/**
		 * Builds the error response. An HTTP exception is sent with its code and data. Any other exception or error
		 * is a 500 with a generic message: the details are logged, no internal message reaches the client.
		 * @param error the error
		 * @param request the request
		 * @return the error response
		 */
		private Data handleError(Throwable error, Message request)
		{
			Data data = Data.map().put("isHttpResponse", true);
			if( error instanceof HttpException )
			{
				data.put("code", ((HttpException) error).code)
					.put("body", json(((HttpException) error).data))
					.put("mime", "application/json");
				// the internal cause of an HTTP error is not sent to the client: it is logged
				if( error.getCause() != null )
					Manager.of(Logger.class).info(Endpoint.class, error);
			}
			else
			{
				Manager.of(Logger.class).info(Endpoint.class, error);
				data.put("code", 500)
					.put("body", HttpResponse.reason(500))
					.put("mime", "text/plain");
			}
			
			Manager.of(Logger.class).fine(Endpoint.class, "HTTP CODE {} : {} {}", 
					data.get("code"),
					request.content().asString("method"),
					request.content().asString("path"));
			
			return data;
		}
		
		private static final String[] DAYS = {"Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"};
		private static final String[] MONTHS = {"Dec", "Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"};
	
		private volatile String dateCache = null;
		private volatile long dateAt = 0;
		private String getDate()
		{
			long currentTimeSeconds = System.currentTimeMillis() / 1000;
			if( currentTimeSeconds != dateAt )
			{
				// Example: Wed, 21 Oct 2015 07:28:00 GMT
	
				ZonedDateTime now = ZonedDateTime.now(ZoneId.of("GMT"));
				
				StringBuilder sb = new StringBuilder();
				sb.append(DAYS[now.getDayOfWeek().getValue()]);
				sb.append(", ");
				if( now.getDayOfMonth() < 10 ) sb.append('0');
				sb.append(now.getDayOfMonth());
				sb.append(' ');
				sb.append(MONTHS[now.getMonthValue()]);
				sb.append(' ');
				sb.append(now.getYear());
				sb.append(' ');
				if( now.getHour() < 10 ) sb.append('0');
				sb.append(now.getHour());
				sb.append(':');
				if( now.getMinute() < 10 ) sb.append('0');
				sb.append(now.getMinute());
				sb.append(':');
				if( now.getSecond() < 10 ) sb.append('0');
				sb.append(now.getSecond());
				sb.append(" GMT");
				
				dateCache = sb.toString();
				dateAt = currentTimeSeconds;
			}
			return dateCache;
		}
	}
	
	@Override
	protected Class<? extends Router.Type> defaultTarget() { return Router.Type.class; }
	@Override
	protected Supplier<? extends Router.Type> defaultCreator() { return Router.Type::new; }
	
	@Override
	public Action.Template template()
	{
		return super.template()
			.input(new Channel("request")
				.summary("Request")
				.description("This channel expects a valid http request in input"))
			.output(new Channel("response")
				.summary("Response")
				.description("This channel will output the endpoint response to be sent to the client"))
			.creator(Type::new)
			.summary("Http Router")
			.description("Routes the HTTP request to the proper related endpoint.")
			.add(new Parameter("host")
				.summary("Virtual Host")
				.description("A wildcard filter to match the requested host: a host name (words delimited by '.') or a bracketed IPv6 address, without a port. The port of the request is ignored and the comparison is case-insensitive, otherwise literal: an IPv6 address matches only as written, so write it in the canonical compressed form clients normally send (RFC 5952, such as '[2001:db8::1]'). Use this parameter to apply virtual host routing. Default: '#'.")
				.format(Parameter.Format.TEXT)
				.rule(HttpResponse::isHostPattern)
				.optional(true)
				.defaultValue("#")
				)
			.add(new Parameter("path")
				.summary("Virtual Path")
				.description("A wildcard filter to restrict the delivered URLs, words delimited by '/'. Default: '#'.")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.WILDCARD_PATH)
				.optional(true)
				.defaultValue("#")
				)
			.add(new Parameter("strict")
				.summary("Strict matching")
				.description("If true, requests that do not match the virtual host or virtual path are answered with a 404. "
					+ "If false, they are ignored so that another router can handle them. Only enable this when this router is the sole receiver of the requests. Default: false.")
				.rule(Parameter.Rule.BOOLEAN)
				.format(Parameter.Format.BOOLEAN)
				.optional(true)
				.defaultValue(false)
				)
			.add(new Relationship("filters")
				.category(Filter.class)
				.summary("Filters")
				.description("List of request and response filters to apply to this router and all related endpoints.")
				)
			.add(new Relationship("endpoints")
				.category(Endpoint.class)
				.summary("Endpoints")
				.description("List of endpoints accessible via this router.")
				)
			.add(new Parameter("allfilters")
				.summary("Use all filters")
				.description("If true, this router will use all filters in the registry regardless if they are listed as relationship.")
				.rule(Parameter.Rule.BOOLEAN)
				.format(Parameter.Format.BOOLEAN)
				.optional(true)
				.defaultValue(true)
				)
			.add(new Parameter("allendpoints")
					.summary("Use all endpoints")
					.description("If true, this router will use all endpoints in the registry regardless if they are listed as relationship.")
					.rule(Parameter.Rule.BOOLEAN)
					.format(Parameter.Format.BOOLEAN)
					.optional(true)
					.defaultValue(true)
				)
			;
	}
}
