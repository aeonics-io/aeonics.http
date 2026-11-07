package aeonics.http.filter;

import java.util.Objects;
import java.util.function.Supplier;

import aeonics.data.Data;
import aeonics.entity.Message;
import aeonics.http.Filter;
import aeonics.http.HttpResponse;
import aeonics.template.Template;

public class HttpsFilter extends Filter
{
	private static class Type extends Filter.Request
	{
		public Data filter(Message request)
		{
			if( request.connection().isSecure() )
				return null;

			// certificate issuance (ACME challenges) must remain reachable in plain http,
			// checked on the normalized path so that a dot-segment cannot reach the exemption
			String path = HttpResponse.normalizePath(Objects.requireNonNullElse(request.content().asString("path"), ""));
			if( path.startsWith("/.well-known/") )
				return null;

			// the asterisk-form (OPTIONS *) designates the server itself: its root
			String url = "https://" + request.content().get("headers").asString("host")
				+ HttpResponse.location(path.equals("*") ? "/" : path, request.content().get("get"));

			return Data.map()
				.put("isHttpResponse", true)
				.put("code", 308)
				.put("headers", Data.map()
					.put("Location", url)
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
