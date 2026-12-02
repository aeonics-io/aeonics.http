package aeonics.http;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import aeonics.data.Data;
import aeonics.entity.Entity;
import aeonics.entity.Message;
import aeonics.entity.Registry;
import aeonics.entity.Step;
import aeonics.entity.Step.Destination;
import aeonics.entity.Step.Origin;
import aeonics.entity.Storage;
import aeonics.entity.security.Token;
import aeonics.entity.security.User;
import aeonics.http.protocol.Http1;
import aeonics.http.protocol.HttpProtocol;
import aeonics.manager.Manager;
import aeonics.manager.Security;
import aeonics.template.Channel;
import aeonics.template.Item;
import aeonics.template.Parameter;
import aeonics.template.Relationship;
import aeonics.util.StringUtils;
import aeonics.util.Tuples.Tuple;
import aeonics.util.Callback;
import aeonics.util.Functions.BiConsumer;
import aeonics.util.Functions.BiFunction;
import aeonics.util.Functions.Function;
import aeonics.util.Functions.Supplier;
import aeonics.util.Functions.TriConsumer;
import aeonics.util.Functions.TriFunction;
import aeonics.util.Json;

/**
 * This item represents an HTTP endpoint that will produce a response to a request.
 * <p>Endpoints are matched against the decoded request path. The path is percent-decoded, except for an encoded
 * slash and an encoded percent that stay encoded as {@code %2F} and {@code %25}. An encoded slash therefore never
 * creates a new path segment. A path parameter of a {@link Rest} endpoint receives it as is: the request path
 * {@code /files/a%2Fb} matches the url {@code /files/{name}} and the {@code name} parameter is {@code a%2Fb}.</p>
 */
public abstract class Endpoint extends Item<Endpoint.Type>
{
	/**
	 * Reads the value of a parameter as sent by the client: the text of a JSON parameter is decoded here, where it
	 * enters the platform, before the parameter binds it.
	 * @param parameter the parameter
	 * @param value the value sent, empty when the client sent none
	 * @return the value to resolve
	 * @throws HttpException 400 if the text of a JSON parameter nests too deep or uses a container as an object key
	 */
	static Data requestValue(Parameter parameter, Data value) throws HttpException
	{
		try { return parameter.decode(value); }
		catch(IllegalArgumentException e) { throw new HttpException(400, e); }
	}
	
	/**
	 * Superclass template for endpoints
	 */
	public static class Template extends aeonics.template.Template<Endpoint.Type>
	{
		public Template(Class<? extends Endpoint.Type> target, Class<? extends Endpoint> type)
		{
			super(target, type, Endpoint.class);
		}
		
		/**
		 * Documentation of the return value of the endpoint
		 */
		private String returns = null;
		
		/**
		 * Returns the documentation of the endpoint return value
		 * @return the documentation of the endpoint return value
		 */
		public String returns() { return returns; }
		
		/**
		 * Sets the documentation of the endpoint return value
		 * @param value the documentation of the endpoint return value
		 * @return this
		 */
		public Endpoint.Template returns(String value) { returns = value; return this; }
		
		@Override
		public Data export()
		{
			return super.export()
				.put("returns", returns());
		}
	}
	
	/**
	 * This is the base endpoint.
	 */
	@SuppressWarnings("unchecked")
	public abstract static class Type extends Entity
	{
		/**
		 * Empty constructor
		 */
		protected Type() { super(); }
		
		/**
		 * Accepted HTTP method
		 */
		private String method = "GET";
		
		/**
		 * Returns the HTTP method this endpoint accepts
		 * @return the HTTP method this endpoint accepts
		 */
		public String method() { return method; }
		
		/**
		 * Set the HTTP method this endpoint accepts.
		 * <p>A CORS preflight reaches the flow without the http authorization, as browsers send it without
		 * credentials: an endpoint that accepts the OPTIONS method on a path the http policies guard runs without them.</p>
		 * @param value the HTTP method this endpoint accepts
		 * @param <T> this endpoint type
		 * @return this
		 */
		public <T extends Endpoint.Type> T method(String value) { method = value; return (T) this; }
		
		/**
		 * The URL of this endpoint
		 */
		private String url = null;
		
		/**
		 * Returns the URL of this endpoint
		 * @return the URL of this endpoint
		 */
		public String url() { return url; }
		
		/**
		 * Sets the URL of this endpoint.
		 * The URL is compared to the decoded request path, in which {@code %2F} and {@code %25} stay encoded.
		 * @param value the URL of this endpoint
		 * @param <T> this endpoint type
		 * @return this
		 */
		public <T extends Endpoint.Type> T url(String value) { url = value; return (T) this; }
		
		/**
		 * Returns true if the provided URL matches this endpoint
		 * @param url the URL to compare
		 * @return true if the provided URL matches this endpoint
		 */
		public boolean matchesPath(String url)
		{
			if( url == null || url.isEmpty() ) return false;
			return url.equals(url());
		}
		
		/**
		 * Returns true if the provided HTTP method matches this endpoint
		 * @param method the HTTP method to compare
		 * @return true if the provided HTTP method matches this endpoint
		 */
		public boolean matchesMethod(String method)
		{
			if( method == null || method.isEmpty() ) return false;
			return method.equals(method());
		}
		
		/**
		 * Processes the request and generates a response.
		 * 
		 * <p>The generated response can be any of the following:</p>
		 * <ul>
		 * <li>null or an empty value: a 204 response is sent</li>
		 * <li>an exception: it is the same as if you throw it</li>
		 * <li>a non-empty scalar data type: it is sent as its JSON representation (a string is quoted) with an <code>'application/json'</code> mime type and a code 200</li>
		 * <li>a list or map data type: it is converted to its JSON representation and sent with an <code>'application/json'</code> mime type and a code 200, also when it is empty</li>
		 * <li>a special response data map containing:
		 * 		<ul>
		 * 		<li>isHttpResponse [required]: true [required]</li>
		 * 		<li>code: the http status code to send. Default 200, or 204 when the body is null or an empty value (an empty map or list is content).</li>
		 * 		<li>status: the http status text. If not specified, it will be derived from the response code.</li>
		 * 		<li>mime: the mime type to send. Default 'application/octet-stream'.</li>
		 * 		<li>body: the content to send (if a data map or list, then its JSON representation is used). Default to "".</li>
		 * 		<li>headers: any http response headers to send as a data map.</li>
		 * 		</ul>
		 * </li>
		 * </ul>
		 * @param request the original message data
		 * @return the generated response
		 * @throws Exception if anything happens, the exception propagates as is (an {@link HttpException} is answered
		 * with its code, anything else with a 500)
		 */
		public abstract Data process(Message request) throws Exception;
		
		@Override
		public Data export() { return super.export().put("method", method()).put("url", url()); }
		@Override
		public String name() { return method() + " " + url(); }
		@Override
		public <T extends Entity> T name(String value) { return (T) this; }
		
		/**
		 * Hardcoded category to the {@link Endpoint} class
		 */
		@Override
		public final String category() { return StringUtils.toLowerCase(Endpoint.class); }
	}
	
	protected Class<? extends Endpoint> category() { return Endpoint.class; }
	
	@Override
	public Endpoint.Template template()
	{
		return new Endpoint.Template(target(), this.getClass()).creator(creator());
	}
	
	// =========================================
	//
	// REST ENDPOINT
	//
	// =========================================
	
	/**
	 * This is the base REST endpoint.
	 * <p>There are two recommended ways to create your own endpoint.
	 * The first method allows to provide the data processing function and registers automatically the template in
	 * the factory and the instance in the registry:</p>
	 * <pre>
	 * Endpoint.Rest.Type endpoint = new Endpoint.Rest() { } // &lt;-- note the '{ }' to create a new anonymous class
	 *     
	 *     .template() // &lt;-- create the template and register it in the factory
	 *     
	 *     // add all your template documentation
	 *     .summary("Says hello to the world")
	 *     
	 *     .create() // &lt;-- create an instance of the entity and register it in the registry
	 *     .&lt;Rest.Type&gt;cast()
	 *     
	 *     // set the rest endpoint logic
	 *     .process(() -&gt; Data.map().put("hello", "world")) // &lt;-- the endpoint logic
	 *     
	 *     // set the generic endpoint settings
	 *     .url("/hello")
	 *     .method("GET");
	 * </pre>
	 * 
	 * <p>If you need more control over the endpoint behavior such as private member variables or multiple
	 * methods, then you need to declare a custom entity end register it <b>before</b> calling the template method:</p>
	 * <pre>
	 * public static class Hello extends Endpoint.Rest.Type {
     *     private String who = "world";
	 *     private Data hello() { return Data.map().put("hello", who); }
	 *     public Data process() { return hello(); }
	 * }
	 * 
	 * Endpoint.Rest.Type endpoint = new Endpoint.Rest() { } // &lt;-- note the '{ }' to create a new anonymous class
	 *     
	 *     // register the custom entity before calling the template
	 *     .target(Hello.class)
	 *     .creator(Hello::new)
	 *     
	 *     .template() // &lt;-- create the template and register it in the factory
	 *     
	 *     // add all your template documentation
	 *     .summary("Says hello to the world")
	 *     
	 *     .create() // &lt;-- create an instance of the entity and register it in the registry
	 *     
	 *     // set the generic endpoint settings
	 *     .url("/hello")
	 *     .method("GET");
	 * </pre>
	 * 
	 * <p>The url may declare path parameters between curly braces, such as {@code /files/{name}}. Each path parameter
	 * matches one or more characters of a single path segment, the literal text around it must match as written
	 * ({@code /user/{id}.json} matches {@code /user/42.json} only), and its value is added to the <code>GET</code>
	 * parameters. A path parameter name is made of letters, digits and {@code _}, a name is declared once, and a path
	 * segment holds at most one path parameter: a url that breaks these rules, or holds a brace outside a path
	 * parameter, is refused when it is set. The value is taken from the decoded path, in which an encoded slash and
	 * an encoded percent stay encoded as {@code %2F} and {@code %25}: the parameter receives them as is, for example
	 * {@code a%2Fb}, so an encoded slash never creates a new path segment.</p>
	 */
	public abstract static class Rest extends Endpoint
	{
		/**
		 * This is the base REST endpoint type.
		 * <p>Unless overridden, all instances of this class are marked as internal and not snapshotable in the constructor.</p>
		 */
		@SuppressWarnings("unchecked")
		public static class Type extends Endpoint.Type
		{
			public Type()
			{
				super();
				internal(true);
				snapshotMode(SnapshotMode.NONE);
			}

			/**
			 * {@inheritDoc}
			 * <p>The url is made absolute, then checked: a path parameter name is made of letters, digits and
			 * {@code _}, a name is declared once, a path segment holds at most one path parameter, and no brace stands
			 * outside a path parameter.</p>
			 * @throws IllegalArgumentException if the url is null or breaks these rules, the url is not changed then
			 */
			@Override
			public <T extends Endpoint.Type> T url(String value)
			{
				Route r = route(value);
				// the route is one value: a request routed while the url changes sees the old route or the new one whole
				route = r;
				super.url(r.url);
				return (T) this;
			}
			
			/**
			 * {@inheritDoc}
			 * <p>It is the url of the route the endpoint matches with.</p>
			 */
			@Override
			public String url()
			{
				Route r = route;
				return r == null ? null : r.url;
			}
			
			/**
			 * The url, the pattern that matches it and extracts its path parameters (null for a url without any),
			 * and the names of the path parameters in order
			 */
			private static class Route
			{
				final String url;
				final Pattern pattern;
				final List<String> names;
				
				Route(String url, Pattern pattern, List<String> names)
				{
					this.url = url;
					this.pattern = pattern;
					this.names = names;
				}
			}
			
			/**
			 * The route of the url, null until a url is set
			 */
			private volatile Route route = null;
			
			/**
			 * A valid path parameter name
			 */
			private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_]+");
			
			/**
			 * Checks the url and prepares the extraction of its path parameters
			 * @param url the endpoint url
			 * @return the route of the url, made absolute
			 * @throws IllegalArgumentException if the url is null or not a valid url template
			 */
			private static Route route(String url)
			{
				if( url == null ) throw new IllegalArgumentException("The url is null");
				// make absolute url
				if( !url.startsWith("/") ) url = "/" + url;
				
				List<String> names = new ArrayList<String>();
				StringBuilder sb = new StringBuilder();
				int literal = 0;
				// whether the current path segment already holds a path parameter
				boolean parameter = false;
				for( int i = 0; i < url.length(); i++ )
				{
					char c = url.charAt(i);
					if( c == '/' ) parameter = false;
					else if( c == '}' )
						throw new IllegalArgumentException("Invalid url " + url + ": a closing brace stands outside a path parameter");
					else if( c == '{' )
					{
						int close = url.indexOf('}', i);
						if( close < 0 ) throw new IllegalArgumentException("Invalid url " + url + ": a brace is not closed");
						String name = url.substring(i + 1, close);
						if( !NAME.matcher(name).matches() )
							throw new IllegalArgumentException("Invalid url " + url + ": the path parameter name '" + name + "' must be made of letters, digits and _");
						if( parameter )
							throw new IllegalArgumentException("Invalid url " + url + ": the path parameters " + names.get(names.size() - 1) + " and " + name + " are in the same path segment");
						if( names.contains(name) )
							throw new IllegalArgumentException("Invalid url " + url + ": the path parameter " + name + " is declared twice");
						
						parameter = true;
						names.add(name);
						sb.append(Pattern.quote(url.substring(literal, i)));
						sb.append("([^/]+?)");
						literal = close + 1;
						i = close;
					}
				}
				
				if( names.isEmpty() ) return new Route(url, null, List.of());
				sb.append(Pattern.quote(url.substring(literal)));
				return new Route(url, Pattern.compile(sb.toString()), List.copyOf(names));
			}
			
			/**
			 * Returns true if the provided URL matches this endpoint
			 * @param url the URL to compare
			 * @return true if the provided URL matches this endpoint
			 */
			@Override
			public boolean matchesPath(String url)
			{
				if( url == null || url.isEmpty() ) return false;
				Route r = route;
				if( r == null ) return false;
				if( r.pattern == null ) return url.equals(r.url);
				return r.pattern.matcher(url).matches();
			}
			
			/**
			 * Handler in case of error
			 */
			private TriFunction<Data, User.Type, Throwable, Object> errorHandler = null;
			
			/**
			 * Sets an error handler for this endpoint. This is the opportunity to catch the error and return another response instead.
			 * <p>The handler has the following signature: <code>TriFunction&lt;Data, User.Type, Throwable, Data&gt;</code></p>
			 * <ol>
			 * <li>The first argument represents the http request parameters. It may be null if the error is triggered while parsing the parameters.</li>
			 * <li>The second argument is the authenticated user, or {@link User#ANONYMOUS}</li>
			 * <li>The third argument is the error thrown: an exception, or an {@link Error} such as a stack overflow</li>
			 * <li>The handler should return a new response, or null to propagate the error in the response</li>
			 * </ol>
			 * <p>If the handler throws or returns an exception, it has precedence over the endpoint error and will be sent as a response instead.
			 * The output from this handler will be processed by the after handler.</p>
			 * @param <T> this
			 * @param handler the error handler
			 * @return this
			 */
			public <T extends Endpoint.Rest.Type> T error(TriFunction<Data, User.Type, Throwable, Object> handler) { errorHandler = handler; return (T) this; }
			
			/**
			 * Sets an error handler for this endpoint.
			 * The consumer cannot return a value to override the response, but may throw another exception if needed.
			 * @see #error(TriFunction)
			 * @param <T> this
			 * @param handler the error handler
			 * @return this
			 */
			public <T extends Endpoint.Rest.Type> T error(TriConsumer<Data, User.Type, Throwable> handler) { return error((request, user, error) -> { handler.accept(request, user, error); return null; }); }
			
			/**
			 * Handler called before processing the request
			 */
			private BiFunction<Data, User.Type, Object> beforeHandler = null;
			
			/**
			 * Sets a handler to intercept the request before it is processed by this endpoint.
			 * <p>It is the place to perform precondition or security checks and alter the input parameters if needed.
			 * The handler has the following signature: <code>BiFunction&lt;Data, User.Type, Data&gt;</code></p>
			 * <ol>
			 * <li>The first argument represents the http request parameters</li>
			 * <li>The second argument is the authenticated user</li>
			 * <li>The handler may return a totally new request data object, or null to keep the original</li>
			 * </ol>
			 * <p>It is allowed for the handler to modify the original request data in-place and return null afterwards.
			 * If the handler throws or returns an exception, it will proceed through the error handler.</p>
			 * @param <T> this
			 * @param handler the before processing handler
			 * @return this
			 */
			public <T extends Endpoint.Rest.Type> T before(BiFunction<Data, User.Type, Object> handler) { beforeHandler = handler; return (T) this; }
			
			/**
			 * Sets a handler to intercept the request before it is processed by this endpoint.
			 * The consumer cannot return a value to override the request, but may still modify it in-place or throw an exception if needed.
			 * @see #before(BiFunction)
			 * @param <T> this
			 * @param handler the before processing handler
			 * @return this
			 */
			public <T extends Endpoint.Rest.Type> T before(BiConsumer<Data, User.Type> handler) { return before((parameters, user) -> { handler.accept(parameters, user); return null; }); }
			
			/**
			 * Handler called after processing the request
			 */
			private TriFunction<Data, User.Type, Data, Object> afterHandler = null;
			
			/**
			 * Sets a handler to intercept the response after it has been generated by this endpoint.
			 * <p>It is the place to perform output filtering before sending the response.
			 * The handler has the following signature: <code>TriFunction&lt;Data, User.Type, Data, Data&gt;</code></p>
			 * <ol>
			 * <li>The first argument represents the http request parameters. It may be null if the error handler recovered
			 * from an error triggered while parsing the parameters.</li>
			 * <li>The second argument is the authenticated user</li>
			 * <li>The third argument is the response generated by this endpoint</li>
			 * <li>The handler may return a totally new response data object, or null to keep the original</li>
			 * </ol>
			 * <p>It is allowed for the handler to modify the original response data in-place and return null afterwards.
			 * If the handler throws or returns an exception, it will be directly sent as a response instead without proceeding through the error handler.</p>
			 * @param <T> this
			 * @param handler the after processing handler
			 * @return this
			 */
			public <T extends Endpoint.Rest.Type> T after(TriFunction<Data, User.Type, Data, Object> handler) { afterHandler = handler; return (T) this; }
			
			/**
			 * Sets a handler to intercept the response after it has been generated by this endpoint.
			 * The consumer cannot return a value to override the response, but may still modify it in-place or throw an exception if needed.
			 * @see #after(TriFunction)
			 * @param <T> this
			 * @param handler the after processing handler
			 * @return this
			 */
			public <T extends Endpoint.Rest.Type> T after(TriConsumer<Data, User.Type, Data> handler) { return after((request, user, response) -> { handler.accept(request, user, response); return null; }); }
			
			/**
			 * Processes the request and generates a response.
			 * <p>This method will collect the parameters and execute the <code>before</code>, <code>after</code> and <code>error</code>
			 * handlers as expected.</p>
			 * 
			 * <p>The expected input message request content shall contain:</p>
			 * <ul>
			 * <li>method: the http method</li>
			 * <li>path: the full path url</li>
			 * <li>get: decoded key-value pair query string parameters</li>
			 * <li>post: decoded key-value pair body parameters</li>
			 * <li>files: the key-value pair uploaded files with the parameter name as key and the following value
			 * 		<ul>
			 * 		<li>name: the uploaded file name, without any path</li>
			 * 		<li>mime: the uploaded file mime type</li>
			 * 		<li>content: the uploaded file content</li>
			 * 		</ul>
			 * </li>
			 * <li>body: the raw request body</li>
			 * <li>headers: decoded key-value pair headers</li>
			 * </ul>
			 * 
			 * <p>The generated response can be any of the following:</p>
			 * <ul>
			 * <li>null or an empty value: a 204 response is sent</li>
			 * <li>an exception: it is the same as if you throw it</li>
			 * <li>a non-empty scalar data type: it is sent as its JSON representation (a string is quoted) with an <code>'application/json'</code> mime type and a code 200</li>
			 * <li>a list or map data type: it is converted to its JSON representation and sent with an <code>'application/json'</code> mime type and a code 200, also when it is empty</li>
			 * <li>a special response data map containing:
			 * 		<ul>
			 * 		<li>isHttpResponse [required]: true [required]</li>
			 * 		<li>code: the http status code to send. Default 200, or 204 when the body is null or an empty value (an empty map or list is content).</li>
			 * 		<li>status: the http status text. If not specified, it will be derived from the response code.</li>
			 * 		<li>mime: the mime type to send. Default 'application/octet-stream'.</li>
			 * 		<li>body: the content to send (if a data map or list, then its JSON representation is used). Default to "".</li>
			 * 		<li>headers: any http response headers to send as a data map.</li>
			 * 		</ul>
			 * </li>
			 * </ul>
			 * @param request the original message data
			 * @return the generated response
			 * @throws Exception if anything happens and the error handler does not recover: the exception, returned or
			 * thrown, propagates as is (an {@link HttpException} is answered with its code, anything else with a 500)
			 */
			public final Data process(Message request) throws Exception
			{
				User.Type user = Registry.of(User.class).get(request.user());
				if( user == null ) user = User.ANONYMOUS;
				
				Data params = null;
				Data response = null;
				try
				{
					params = collectAndValidateParameters(request);
					
					if( beforeHandler != null )
					{
						Data new_params = result(beforeHandler.apply(params, user));
						if( new_params != null && !new_params.isNull() ) params = new_params;
					}
					
					response = result(process(params, user, request));
				}
				// an Error (a stack overflow in the handler) goes through the error handler as any other failure
				catch(Throwable t)
				{
					if( errorHandler == null ) throw rethrow(t);
					response = result(errorHandler.apply(params, user, t));
					if( response == null || response.isNull() ) throw rethrow(t);
					// the response of the error handler goes through the after handler as any other response
				}
				
				if( afterHandler != null )
				{
					Data new_response = result(afterHandler.apply(params, user, response));
					if( new_response != null && !new_response.isNull() ) response = new_response;
				}
				
				return response;
			}
			
			/**
			 * Converts the result of a handler to data. A returned exception is the same as a thrown one: it is thrown.
			 * @param result the handler result
			 * @return the result as data
			 * @throws Exception the returned exception
			 */
			private static Data result(Object result) throws Exception
			{
				if( result instanceof Throwable ) throw rethrow((Throwable) result);
				return Data.of(result);
			}
			
			/**
			 * Returns a throwable as it can be thrown from a method that declares {@code Exception}: an exception or an
			 * {@link Error} as is, any other throwable wrapped
			 * @param t the throwable
			 * @return the exception to throw
			 */
			private static Exception rethrow(Throwable t)
			{
				if( t instanceof Exception ) return (Exception) t;
				if( t instanceof Error ) throw (Error) t;
				return new RuntimeException(t);
			}
			
			/**
			 * Process function with 3 parameters
			 */
			private TriFunction<Data, User.Type, Message, Object> processor1 = null;
			
			/**
			 * Sets the process function that will replace the {@link #process(Data, User.Type, Message)} method.
			 * @param <T> this
			 * @param processor the process function with 3 input parameters
			 * @return this
			 */
			public <T extends Endpoint.Rest.Type> T process(TriFunction<Data, User.Type, Message, Object> processor) { this.processor1 = processor; return (T) this; }
			
			/**
			 * Processes the request and generates a response.
			 * You may override this method if you only need the validated input parameters but also the original message data.
			 * @param params the validated input parameters
			 * @param user the associated user
			 * @param request the original message data
			 * @return the endpoint response
			 * @throws Exception if anything happens, the exception propagates as is
			 * @see #process(Message)
			 */
			public Data process(Data params, User.Type user, Message request) throws Exception
			{
				if( processor1 != null ) return result(processor1.apply(params, user, request));
				else return process(params, user);
			}
			
			/**
			 * Process function with 2 parameters
			 */
			private BiFunction<Data, User.Type, Object> processor2 = null;
			
			/**
			 * Sets the process function that will replace the {@link #process(Data, User.Type)} method.
			 * @param <T> this
			 * @param processor the process function with 2 input parameters
			 * @return this
			 */
			public <T extends Endpoint.Rest.Type> T process(BiFunction<Data, User.Type, Object> processor) { this.processor2 = processor; return (T) this; }
			
			/**
			 * Processes the request and generates a response.
			 * You may override this method if you only need the validated input parameters.
			 * @param params the validated input parameters
			 * @param user the associated user
			 * @return the endpoint response
			 * @throws Exception if anything happens, the exception propagates as is
			 * @see #process(Message)
			 */
			public Data process(Data params, User.Type user) throws Exception
			{
				if( processor2 != null ) return result(processor2.apply(params, user));
				else return process(params);
			}
			
			/**
			 * Process function with 1 parameter
			 */
			private Function<Data, Object> processor3 = null;
			
			/**
			 * Sets the process function that will replace the {@link #process(Data)} method.
			 * @param <T> this
			 * @param processor the process function with 1 input parameter
			 * @return this
			 */
			public <T extends Endpoint.Rest.Type> T process(Function<Data, Object> processor) { this.processor3 = processor; return (T) this; }
			
			/**
			 * Processes the request and generates a response.
			 * You may override this method if you only need the validated input parameters.
			 * @param params the validated input parameters
			 * @return the endpoint response
			 * @throws Exception if anything happens, the exception propagates as is
			 * @see #process(Message)
			 */
			public Data process(Data params) throws Exception
			{
				if( processor3 != null ) return result(processor3.apply(params));
				else return process();
			}
			
			/**
			 * Process function without parameters
			 */
			private Supplier<Object> processor4 = null;
			
			/**
			 * Sets the process function that will replace the {@link #process()} method.
			 * @param <T> this
			 * @param processor the process function without input parameters
			 * @return this
			 */
			public <T extends Endpoint.Rest.Type> T process(Supplier<Object> processor) { this.processor4 = processor; return (T) this; }
			
			/**
			 * Processes the request and generates a response.
			 * You may override this method if you do not need any input parameters.
			 * @return the endpoint response
			 * @throws Exception if anything happens, the exception propagates as is
			 * @see #process(Message)
			 */
			public Data process() throws Exception
			{
				if( processor4 != null ) return result(processor4.get());
				else return Data.of(null);
			}
			
			/**
			 * Collects input parameters based on the original message data.
			 * All parameters are validated according to this instance's {@link #parameters()}.
			 * <p>The parameters are collected regardless of their provenance in the original request.
			 * The order of precedence is first <code>GET</code> parameters, then <code>POST</code> parameters,
			 * then <code>FILES</code> parameters.</p>
			 * <p>If the parameter is not found in the request, the configured default value is used.</p>
			 * <p>Path parameters declared in the url are added to the <code>GET</code> parameters as they appear in the
			 * decoded path, where {@code %2F} and {@code %25} stay encoded: a path parameter may hold {@code a%2Fb}.</p>
			 * 
			 * @param request the original message data
			 * @return a key-value pair of all parameters and their value
			 * @throws Exception if any parameter validation fails or if the input message is malformed
			 */
			public Data collectAndValidateParameters(Message request) throws Exception
			{
				// add url parameters as GET parameters
				Route r = route;
				if( r != null && r.pattern != null )
				{
					Matcher m = r.pattern.matcher(request.content().asString("path"));
					if( m.matches() )
					{
						Data get = request.content().get("get");
						if( !get.isMap() )
						{
							get = Data.map();
							request.content().put("get", get);
						}
						for( int i = 0; i < r.names.size(); i++ )
							get.put(r.names.get(i), m.group(i+1));
					}
				}
				
				Data params = Data.map();
				for( Tuple<Data, Parameter> p : parameters().values() )
				{
					Data value = Data.empty();
					if( value.isNull() && request.content().isMap("get") )
						value = request.content().get("get").get(p.b.name());
					if( value.isNull() && request.content().isMap("post") )
						value = request.content().get("post").get(p.b.name());
					if( value.isNull() && request.content().isMap("files") )
						value = request.content().get("files").get(p.b.name());
					
					value = requestValue(p.b, value);
					// a required parameter must be given: checked before the empty default of a map or a list applies
					if( value.isNull() && !p.b.validate(value) )
						throw new HttpException(400, "Parameter validation failed for '" + p.b.name() + "'");
					value = p.b.resolve(value, request.content());
					
					if( !p.b.validate(value) )
						throw new HttpException(400, "Parameter validation failed for '" + p.b.name() + "'");
					params.put(p.b.name(), value);
				}
				return params;
			}
		}
	
		protected Class<? extends Rest.Type> defaultTarget() { return Rest.Type.class; }
		protected java.util.function.Supplier<? extends Rest.Type> defaultCreator() { return Rest.Type::new; }

		@Override
		public Endpoint.Template template()
		{
			return super.template()
				.enforceParameterValidation(false)
				.removeParameter("name");
		}
	}
	
	// =========================================
	//
	// FILE ENDPOINT
	//
	// =========================================
	
	public static class File extends Endpoint
	{
		public static class Type extends Endpoint.Type
		{
			public Storage.Type store()
			{
				return firstRelation("storage");
			}

			/**
			 * {@inheritDoc}
			 * <p>The URL prefix of the files, null to serve them from the root. It is written in its normalized form:
			 * it starts with {@code /} and holds no empty, {@code .} or {@code ..} segment, a trailing {@code /} aside.</p>
			 * @throws IllegalArgumentException if the prefix is not in its normalized form, the prefix is not changed then
			 */
			@Override
			public <T extends Endpoint.Type> T url(String value)
			{
				if( value != null )
				{
					if( !value.startsWith("/") )
						throw new IllegalArgumentException("Invalid url prefix " + value + ": it must start with /");
					String[] segments = value.substring(1).split("/", -1);
					for( int i = 0; i < segments.length; i++ )
					{
						if( segments[i].equals(".") || segments[i].equals("..") )
							throw new IllegalArgumentException("Invalid url prefix " + value + ": it holds a . or .. segment");
						if( segments[i].isEmpty() && i < segments.length - 1 )
							throw new IllegalArgumentException("Invalid url prefix " + value + ": it holds an empty segment");
					}
				}
				return super.url(value);
			}

			/**
			 * Returns the storage entry of a URL, or null if the URL is outside the URL prefix of this endpoint
			 * or the entry is outside the storage path. The URL is normalized first and the URL prefix ends at a
			 * segment boundary. A URL ending with {@code /} designates its {@code index.html}, the bare prefix
			 * designates the directory itself.
			 * @param url the decoded URL
			 * @return the storage entry, or null
			 */
			private String entry(String url)
			{
				// the prefix is the same with or without its trailing slash: '/static/' is '/static', the root stays '/'
				String filter = Objects.requireNonNullElse(url(), "/");
				while( filter.length() > 1 && filter.endsWith("/") ) filter = filter.substring(0, filter.length() - 1);
				url = rooted(url);
				if( !url.startsWith(filter) ) return null;
				String rest = url.substring(filter.length());
				if( !filter.endsWith("/") && !rest.isEmpty() && !rest.startsWith("/") ) return null;
				
				if( rest.startsWith("/") ) rest = rest.substring(1);
				if( url.endsWith("/") ) rest += "index.html";
				String base = valueOf("path").asString();
				String entry = base + "/" + rest;
				
				// the storage resolves a key with its own rules (it also reads a backslash as a separator and refuses
				// characters that are not printable text): the resolved entry must still be inside the storage path
				String root, resolved;
				try { root = Storage.normalize(base); resolved = Storage.normalize(entry); }
				catch(IllegalArgumentException e) { return null; }
				if( !root.isEmpty() && !resolved.equals(root) && !resolved.startsWith(root + "/") ) return null;
				return entry;
			}
			
			/**
			 * Returns the normalized URL, starting with {@code /}
			 * @param url the decoded URL, may be null
			 * @return the normalized URL
			 */
			private static String rooted(String url)
			{
				url = Objects.requireNonNullElse(url, "");
				return HttpResponse.normalizePath(url.startsWith("/") ? url : "/" + url);
			}
			
			@Override
			public boolean matchesPath(String url)
			{
				String entry = entry(url);
				if( entry == null ) return false;
				
				Storage.Type store = store();
				if( store == null ) return false;
				
				return store.containsEntry(entry)
					|| store.containsEntry(entry + ".html")
					|| store.containsEntry(entry + "/index.html");
			}
			
			public Data process(Message request) throws Exception
			{
				Storage.Type store = store();
				if( store == null ) throw new HttpException(404);
				
				String path = entry(request.content().asString("path"));
				if( path == null ) throw new HttpException(404);
				if( !store.containsEntry(path) )
				{
					if( store.containsEntry(path + ".html") ) path += ".html";
					else if( store.containsPath(path) && store.containsEntry(path + "/index.html") )
					{
						// /foo/bar is a directory: redirect to /foo/bar/ preserving the query string, relative to this host
						return Data.map()
							.put("isHttpResponse", true)
							.put("code", 301)
							.put("headers", Data.map().put("Location",
								HttpResponse.location(rooted(request.content().asString("path")) + "/", request.content().get("get"))));
					}
				}
				
				byte[] file = store.get(path);
				if( file == null ) throw new HttpException(404);
				
				return Data.map()
					.put("isHttpResponse", true)
					.put("code", 200)
					.put("body", new String(file, StandardCharsets.ISO_8859_1))
					.put("mime", Mime.guess(path));
			}
		}
		
		protected Class<? extends File.Type> defaultTarget() { return File.Type.class; }
		protected java.util.function.Supplier<? extends File.Type> defaultCreator() { return File.Type::new; }

		@Override
		public Endpoint.Template template()
		{
			return super.template()
				.summary("Storage mapping")
				.description("This endpoint is a direct mapping to a storage location and responds with the target content if present. "
					+ "If set, the URL of this endpoint acts as a prefix to filter which requests can be answered by this endpoint.")
				.add(new Relationship("storage")
					.category(Storage.class)
					.summary("Storage")
					.description("The target storage in which to fetch content.")
					.max(1))
				.add(new Parameter("path")
					.summary("Storage path")
					.description("The path prefix in the storage in case content should be fetched from a subdirectory.")
					.format(Parameter.Format.TEXT)
					.optional(true).defaultValue(""))
				.<Endpoint.Template>cast()
				.returns("This endpoint returns the corresponding content from the storage with a status code 200.")
				;
		}
	}
	
	// =========================================
	//
	// WEBSOCKET ENDPOINT
	//
	// =========================================
	
	public static class Websocket extends Endpoint
	{
		@SuppressWarnings("unchecked")
		public static class Type extends Endpoint.Type
		{
			public Type()
			{
				super();
				internal(true);
				snapshotMode(SnapshotMode.NONE);
			}
			
			/**
			 * The subscription filter delimits message key words on both <code>.</code> and <code>/</code>.
			 */
			private static final char[] filterWordDelimiters = new char[] { '.', '/' };
			
			/**
			 * Returns the key a client message is published with. A {@code ${context:name}} in the key is replaced by
			 * the {@code name} field of the message read as a JSON object, in UTF-8 text; nothing else in the key is
			 * resolved.
			 * @param key the key requested
			 * @param message the client message
			 * @return the key, or null if the key reads the content and the message is not a JSON object text
			 */
			private static String publishingKey(String key, Message message)
			{
				Matcher m = CONTENT_BINDING.matcher(key);
				if( !m.find() ) return key;
				if( message.metadata().asBool("binary") ) return null;
				Data content = Json.decode(new String(message.content().asString().getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8));
				if( content == null || !content.isMap() ) return null;
				return m.reset().replaceAll(r -> Matcher.quoteReplacement(content.getNested(r.group(1)).asString()));
			}
			
			/**
			 * A binding of the publishing key to a field of the message content
			 */
			private static final Pattern CONTENT_BINDING = Pattern.compile("\\$\\{context:(.+?)\\}");
			
			/**
			 * Returns whether a channel of that name is among the channels
			 * @param channels the channels of a step
			 * @param name the channel name
			 * @return true if a channel has that name
			 */
			private static boolean hasChannel(Iterable<Channel> channels, String name)
			{
				for( Channel c : channels ) if( c.name().equals(name) ) return true;
				return false;
			}
			
			private Data upgradeResponse(Message request) throws Exception
			{
				Data headers = request.content().get("headers");
				if( !headers.containsKey("upgrade") || !headers.asString("upgrade").equalsIgnoreCase("websocket") || 
					!headers.containsKey("connection") || !headers.asString("connection").toLowerCase().contains("upgrade") )
					return null;
				
				// RFC 6455 sec. 4.1: the upgrade is an HTTP/1.1 request at least
				double http = request.content().asDouble("version");
				if( http != 0 && http < 1.1 )
					throw new HttpException(400, "Websocket upgrade requires HTTP/1.1");
				
				// RFC 6455 sec. 4.4 and RFC 9110 sec. 15.5.22: a refused version names the version and the protocol to use
				if( !headers.containsKey("sec-websocket-version") || !headers.asString("sec-websocket-version").equals("13") )
					return Data.map().put("isHttpResponse", true).put("code", 426)
						.put("headers", Data.map().put("Sec-WebSocket-Version", "13").put("Upgrade", "websocket"))
						.put("body", Data.map().put("error", Data.map().put("code", 426).put("message", "Unsupported Websocket Version")));
				if( !headers.containsKey("sec-websocket-key") || !StringUtils.isBase64(headers.asString("sec-websocket-key")) )
					throw new HttpException(400, "Invalid Websocket Key");
				
				String key = headers.asString("sec-websocket-key") + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
				key = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
					.digest(key.getBytes(StandardCharsets.ISO_8859_1)));
				
				return Data.map().put("isHttpResponse", true)
					.put("code", 101)
					.put("headers", Data.map()
						.put("Upgrade", "websocket")
						.put("Connection", "Upgrade")
						.put("Sec-Websocket-Accept", key)
						);
			}

			@Override
			public Data process(Message request) throws Exception
			{
				if( User.ANONYMOUS.id().equals(request.user()) )
				{
					// check the Sec-WebSocket-Protocol header for auth
					if( !request.content().get("headers").isEmpty("sec-websocket-protocol") )
					{
						Token token = Manager.of(Security.class).authenticate(request.content().get("headers").asString("sec-websocket-protocol"), true);
						if( token != null && token.isValid() && token.inScope("http") )
						{
							request.metadata().put("token", token);
							
							User.Type current = token.user();
							if( current != null ) request.user(current.id()); 
						}
					}
				}
					
				Data params = collectAndValidateParameters(request);
				final User.Type user = Objects.requireNonNullElse(Registry.of(User.class).get(request.user()), User.ANONYMOUS);
				if( beforeHandler != null ) beforeHandler.accept(params, user);
				
				Data response = upgradeResponse(request);
				if( response == null || response.asInt("code") != 101 ) return response;
				
				// every check is done before the websocket takes the connection over: a refused upgrade leaves it to HTTP
				Step.Type next = null;
				if( !params.isEmpty("publish") )
				{
					next = Registry.of(Step.class).get(params.asString("publish"));
					if( next == null ) throw new HttpException(422, "Unknown publishing entity");
					if( !hasChannel(next.template().<Step.Template>cast().inputs(), params.asString("input")) )
						throw new HttpException(422, "Unknown publishing input channel");
				}
				Step.Type previous = null;
				if( !params.isEmpty("subscribe") )
				{
					previous = Registry.of(Step.class).get(params.asString("subscribe"));
					if( previous == null ) throw new HttpException(422, "Unknown subscription entity");
					if( !hasChannel(previous.template().<Step.Template>cast().outputs(), params.asString("output")) )
						throw new HttpException(422, "Unknown subscription output channel");
				}
				// RFC 6455 sec. 4.1: the client waits for the 101 before sending frames
				HttpProtocol http = HttpProtocol.of(request.connection());
				if( (http instanceof Http1 && ((Http1) http).holdsOctets()) || request.connection().hasNext() )
					throw new HttpException(400, "Data sent before the upgrade");
				
				final aeonics.http.protocol.Websocket ws = new aeonics.http.protocol.Websocket(request.connection());
				
				if( next != null )
				{
					Origin.Type o = new Origin() { }
						.template()
						.summary("Websocket")
						.<Origin.Template>cast()
						.output(new Channel("data").summary("Data").description("Messages received from the connected party"))
						.create()
						.internal(true)
						.snapshotMode(SnapshotMode.NONE)
						.cast();
					o.start();
					o.link("data", next, params.asString("input"));
						
					final String key = params.asString("key");
					ws.onRequest().then((message, websocket) ->
					{
						message.user(user.id());
						String k = publishingKey(key, message);
						// a message the key cannot be read from breaks the protocol the client agreed to
						if( k == null )
						{
							ws.close(1007);
							return;
						}
						message.key(k);
						o.produce(message, "data");
					});
					
					ws.connection().onClose().then(Callback.once((x, y) -> 
					{
						ws.onRequest().clear();
						o.internal(false);
						Registry.of(Step.class).remove(o.id());
					}));
				}
				
				if( previous != null )
				{
					final Step.Type subscribed = previous;
					final String output = params.asString("output");
					final String filter = params.asString("filter");
					Destination.Type d = new Destination() { }
						.template()
						.summary("Websocket")
						.<Destination.Template>cast()
						.input(new Channel("data").summary("Data").description("Send data to the connected party"))
						.create()
						.internal(true)
						.snapshotMode(SnapshotMode.NONE)
						.<Destination.Type>cast()
						.processor((message, input) ->
						{
							if( filter.isEmpty() || StringUtils.simplePathMatches(filter, message.key(), StringUtils.defaultWordWildcards,
								StringUtils.defaultGlobalWildcards, StringUtils.defaultNegators, filterWordDelimiters) )
								ws.send(message.content().asString().getBytes(StandardCharsets.ISO_8859_1),
									message.metadata().asBool("binary") ? aeonics.http.protocol.Websocket.OP_BINARY : aeonics.http.protocol.Websocket.OP_TEXT);
						});
					subscribed.link(output, d, "data");
					
					ws.connection().onClose().then(Callback.once((x, y) -> 
					{
						d.internal(false);
						Registry.of(Step.class).remove(d.id());
						subscribed.unlink(output, d, "data");
					}));
				}
				
				if( cleanupHandler != null )
				{
					ws.connection().onClose().then(Callback.once((x, y) -> 
					{
						cleanupHandler.run();
					}));
				}
				
				return response;
			}
			
			private Data collectAndValidateParameters(Message request) throws Exception
			{
				Data params = Data.map();
				for( Tuple<Data, Parameter> p : parameters().values() )
				{
					Data value = request.content().get("get").get(p.b.name());
					value = requestValue(p.b, value);
					// a required parameter must be given: checked before the empty default of a map or a list applies
					if( value.isNull() && !p.b.validate(value) )
						throw new HttpException(400, "Parameter validation failed for '" + p.b.name() + "'");
					value = p.b.resolve(value, request.content());
					
					if( !p.b.validate(value) )
						throw new HttpException(400, "Parameter validation failed for '" + p.b.name() + "'");
					params.put(p.b.name(), value);
				}
				return params;
			}
			
			/**
			 * Handler called before processing the request
			 */
			private BiConsumer<Data, User.Type> beforeHandler = null;
			
			/**
			 * Sets a handler to intercept the request before it is processed by this endpoint.
			 * <p>It is the place to perform precondition or security checks and alter the input parameters if needed.
			 * The handler has the following signature: <code>BiConsumer&lt;Data, User.Type&gt;</code></p>
			 * <ol>
			 * <li>The first argument represents the http request parameters</li>
			 * <li>The second argument is the authenticated user</li>
			 * </ol>
			 * <p>It is allowed for the handler to modify the original request data in-place.
			 * If the handler throws an exception, it will proceed through the error handler.</p>
			 * @param <T> this
			 * @param handler the before processing handler
			 * @return this
			 */
			public <T extends Endpoint.Websocket.Type> T before(BiConsumer<Data, User.Type> handler) { beforeHandler = handler; return (T) this; }
			
			/**
			 * Handler called after client has disconnected
			 */
			private Runnable cleanupHandler = null;
			
			/**
			 * Sets a handler to cleanup ressources after the connection has been closed.
			 * @param <T> this
			 * @param handler the before processing handler
			 * @return this
			 */
			public <T extends Endpoint.Websocket.Type> T cleanup(Runnable handler) { cleanupHandler = handler; return (T) this; }
		}
		
		protected Class<? extends Websocket.Type> defaultTarget() { return Websocket.Type.class; }
		protected java.util.function.Supplier<? extends Websocket.Type> defaultCreator() { return Websocket.Type::new; }

		@Override
		public Endpoint.Template template()
		{
			return super.template()
				.summary("Websocket endpoint")
				.description("Generic websocket endpoint that publishes and subscribes to the specified topics. A security check is performed by default "
						+ "to verify if the authenticated user is allowed to publish or subscribe to target topics. The authentication token must be sent "
						+ "in the 'Sec-WebSocket-Protocol' header if not set in the regular 'Authentication' header.")
				.add(new Parameter("subscribe")
					.summary("Subscribe")
					.description("The id of the previous flow step to receive messages from.")
					.format(Parameter.Format.TEXT)
					.optional(true))
				.add(new Parameter("output")
					.summary("Subscriber output channel")
					.description("The name of the output channel of the previous flow step when receiving messages.")
					.format(Parameter.Format.TEXT)
					.optional(true))
				.add(new Parameter("filter")
					.summary("Filter")
					.description("The wildcard filter on the message keys for the subscription, words delimited by '.' and '/'.")
					.format(Parameter.Format.TEXT)
					.optional(true)
					.defaultValue("#"))
				.add(new Parameter("publish")
					.summary("Publish")
					.description("The id of the next flow step to forward messages to.")
					.format(Parameter.Format.TEXT)
					.optional(true))
				.add(new Parameter("input")
					.summary("Publisher input channel")
					.description("The name of the input channel of the next flow step when forwarding messages.")
					.format(Parameter.Format.TEXT)
					.optional(true))
				.add(new Parameter("key")
					.summary("Key")
					.description("The publishing key to publish messages. A ${context:name} in the key is replaced by the name field of each message read as a JSON object: a message that is not one closes the connection (1007). Nothing else in the key is resolved.")
					.format(Parameter.Format.TEXT)
					.optional(true)
					.bindable(false)
					.defaultValue("websocket"))
				.<Endpoint.Template>cast()
				.returns("This endpoint opens the websocket communication.")
				.enforceParameterValidation(false)
				.removeParameter("name");
		}
	}
}
