package aeonics.http.filter;

import java.util.function.Supplier;

import aeonics.data.Data;
import aeonics.entity.Message;
import aeonics.http.Filter;
import aeonics.http.HttpResponse;
import aeonics.template.Parameter;
import aeonics.template.Template;

public class CorsFilter extends Filter
{
	private static class Type extends Filter.Response
	{
		public Data filter(Message request, Data response)
		{
			Data headers = response.get("headers");
			// the CORS headers depend on the Origin of the request
			HttpResponse.vary(headers, "Origin");
			
			// Access-Control-Allow-Origin: any origin by default, or only the configured ones
			String origin = request.content().get("headers").asString("origin");
			if( origin.isBlank() || !allowed(origin) ) return null;
			headers.put("Access-Control-Allow-Origin", origin);
			
			// Access-Control-Allow-Credentials
			if( valueOf("credentials").asBool() )
				headers.put("Access-Control-Allow-Credentials", "true");
			
			// a preflight is an OPTIONS request that names the method of the request to come (Fetch standard,
			// CORS-preflight request): any other OPTIONS request is answered as any other request
			String method = request.content().get("headers").asString("access-control-request-method");
			if( request.content().asString("method").equals("OPTIONS") && !method.isBlank() )
			{
				// Access-Control-Allow-Methods
				String acam = valueOf("methods").asString();
				if( !acam.isBlank() )
					headers.put("Access-Control-Allow-Methods", acam.equals("*") ? method : acam);
				
				// Access-Control-Max-Age: how long the browser may reuse this preflight answer
				long maxAge = valueOf("maxage").asLong();
				if( maxAge > 0 )
					headers.put("Access-Control-Max-Age", String.valueOf(maxAge));
				
				// Access-Control-Allow-Headers: the configured list, or the requested headers if any
				String acah = valueOf("headers").asString();
				String requested = request.content().get("headers").asString("access-control-request-headers");
				if( !acah.isBlank() && !acah.equals("*") )
					headers.put("Access-Control-Allow-Headers", acah);
				else if( acah.equals("*") && !requested.isBlank() )
					headers.put("Access-Control-Allow-Headers", requested);
			}

			return null;
		}
		
		/**
		 * Checks the request Origin against the configured origins: {@code *} allows every origin except the opaque
		 * origin {@code null}, otherwise the Origin must be one of the comma-separated origins (compared
		 * case-insensitively). The opaque origin is shared by every sandboxed or local document: it is allowed only
		 * when {@code null} is listed explicitly.
		 * @param origin the request Origin
		 * @return true if the origin is allowed
		 */
		private boolean allowed(String origin)
		{
			origin = origin.strip();
			for( String o : valueOf("origin").asString().split(",") )
			{
				if( o.strip().equalsIgnoreCase(origin) ) return true;
				if( o.strip().equals("*") && !origin.equalsIgnoreCase("null") ) return true;
			}
			return false;
		}
	}

	protected Class<? extends CorsFilter.Type> defaultTarget() { return CorsFilter.Type.class; }
	protected Supplier<? extends CorsFilter.Type> defaultCreator() { return CorsFilter.Type::new; }

	@Override
	public Template<? extends Filter.Type> template()
	{
		return super.template()
			.summary("CORS")
			.description("Adds the CORS headers to the HTTP response.")
			.add(new Parameter("credentials")
				.summary("Access-Control-Allow-Credentials")
				.description("The Access-Control-Allow-Credentials response header tells browsers whether the server allows cross-origin HTTP requests to include credentials. It is sent to allowed origins on every response. The value should be 'true' or 'false'.")
				.rule(Parameter.Rule.BOOLEAN)
				.format(Parameter.Format.BOOLEAN)
				.optional(true)
				.defaultValue(true)
				)
			.add(new Parameter("methods")
				.summary("Access-Control-Allow-Methods")
				.description("The Access-Control-Allow-Methods response header specifies one or more methods allowed when accessing a resource in response to a preflight request. The value should be a comma-delimited list of the allowed HTTP request methods. If the value '*' is used, the value is copied from the request 'Access-Control-Request-Method' header.")
				.format(Parameter.Format.TEXT)
				.optional(true)
				.defaultValue("*")
				)
			.add(new Parameter("origin")
				.summary("Access-Control-Allow-Origin")
				.description("The origins allowed to share the response, as a comma-separated list, or '*' for every origin. An allowed request Origin is echoed in the Access-Control-Allow-Origin response header; a request from another origin gets no CORS header. The opaque origin 'null' (sandboxed iframes, local files) is allowed only when listed explicitly.")
				.format(Parameter.Format.TEXT)
				.optional(true)
				.defaultValue("*")
				)
			.add(new Parameter("maxage")
				.summary("Access-Control-Max-Age")
				.description("How long, in seconds, a browser may reuse a preflight answer before sending another one. 0 or a negative value sends no Access-Control-Max-Age header (the browser default of a few seconds). Browsers cap the value: Chromium at 7200, Firefox at 86400.")
				.format(Parameter.Format.NUMBER)
				.rule(Parameter.Rule.INTEGER)
				.optional(true)
				.defaultValue(7200)
				)
			.add(new Parameter("headers")
				.summary("Access-Control-Allow-Headers")
				.description("The Access-Control-Allow-Headers response header is used in response to a preflight request which includes the Access-Control-Request-Headers to indicate which HTTP headers can be used during the actual request. The value should be a list of headers, separated by commas. If the special value '*' is used, the value is copied from the request 'Access-Control-Request-Headers' header.")
				.format(Parameter.Format.TEXT)
				.optional(true)
				.defaultValue("*")
				);
	}
}
