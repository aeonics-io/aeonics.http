package aeonics.http.filter;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.function.Supplier;

import aeonics.data.Data;
import aeonics.entity.Message;
import aeonics.http.Filter;
import aeonics.template.Template;

public class HttpsFilter extends Filter
{
	private static class Type extends Filter.Request
	{
		public Data filter(Message request)
		{
			if( request.connection().isSecure() )
				return null;

			// certificate issuance (ACME challenges) must remain reachable in plain http
			String path = request.content().asString("path");
			if( path.startsWith("/.well-known/") )
				return null;

			StringBuilder url = new StringBuilder("https://")
				.append(request.content().get("headers").asString("host"))
				.append(path);

			Data get = request.content().get("get");
			if( get != null && get.isMap() && !get.isEmpty() )
			{
				char sep = '?';
				for( Map.Entry<String, Data> p : get.entrySet() )
				{
					url.append(sep)
						.append(URLEncoder.encode(p.getKey(), StandardCharsets.UTF_8).replace("+", "%20"))
						.append('=')
						.append(URLEncoder.encode(p.getValue().asString(), StandardCharsets.UTF_8).replace("+", "%20"));
					sep = '&';
				}
			}

			return Data.map()
				.put("isHttpResponse", true)
				.put("code", 308)
				.put("headers", Data.map()
					.put("Location", url.toString())
					.put("Strict-Transport-Security", "max-age=2592000; includeSubDomains")
				);
		}
	}
	
	protected Class<? extends HttpsFilter.Type> defaultTarget() { return HttpsFilter.Type.class; }
	protected Supplier<? extends HttpsFilter.Type> defaultCreator() { return HttpsFilter.Type::new; }

	@Override
	public Template<? extends Filter.Type> template()
	{
		return super.template()
			.summary("Force HTTPS")
			.description("Forces a redirect to the same page in HTTPS with HSTS header, except for the '/.well-known/' path. "
				+ "The default instance is only created and linked to the default HTTP router if the 'forcehttps' configuration of the HTTP server is set (true by default) "
				+ "when the default HTTP server is initialized.");
	}
}
