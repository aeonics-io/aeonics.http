package aeonics.http;

import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.function.Supplier;

import aeonics.data.Data;
import aeonics.entity.Message;
import aeonics.entity.Step.Destination;
import aeonics.manager.Logger;
import aeonics.manager.Manager;
import aeonics.template.Channel;

public class HttpResponse extends Destination
{
	private static class Type extends Destination.Type
	{
		@Override
		public void process(Message message, String input)
		{
			if( !input.equals("response") ) return;
			if( message.connection() == null ) throw new IllegalStateException("The message does not have an active connection bound");
			
			int code = 0;
			try
			{
				Data c = message.content();
				Data h = c.get("headers");
				
				// FIX Content-Length AND Content-Type
				Charset charset = StandardCharsets.ISO_8859_1;
				String mime = c.asString("mime");
				if( !h.containsKey("Content-Encoding") && (mime.startsWith("text/") || mime.startsWith("application/json")) )
				{
					int i = mime.indexOf("charset=");
					if( i < 0 ) { mime += "; charset=UTF-8"; charset = StandardCharsets.UTF_8; }
					else
					{
						try { charset = Charset.forName(mime.substring(i)); }
						catch(Exception e) { Manager.of(Logger.class).fine(getClass(), e); }
					}
				}
				byte[] body = c.asString("body").getBytes(charset);
				h.put("Content-Length", body.length);
				if( body.length > 0 )
					h.put("Content-Type", mime);
				else
					h.remove("Content-Type");
				
				code = c.asInt("code");
				
				StringBuilder sb = new StringBuilder(768);
				
				// STATUS LINE
				sb.append("HTTP/");
				sb.append(c.asString("version"));
				sb.append(' ');
				sb.append(code);
				sb.append(' ');
				sb.append(c.asString("status"));
				sb.append("\r\n");
				
				// HEADERS
				for( Map.Entry<String, Data> i : h.entrySet() )
				{
					if( i.getValue().isEmpty() ) continue;

					// Sanitize header name (remove CR/LF to prevent header injection)
					String name = i.getKey().replace("\r", "").replace("\n", "");
					if( name.isEmpty() ) continue;

					sb.append(name);
					sb.append(": ");

					if( i.getValue().isList() )
					{
						boolean first = true;
						for( Data v : i.getValue() )
						{
							if( first ) first = false;
							else sb.append(", ");
							// Sanitize header value (remove CR/LF to prevent header injection)
							sb.append(v.asString().replace("\r", "").replace("\n", ""));
						}
					}
					else
						// Sanitize header value (remove CR/LF to prevent header injection)
						sb.append(i.getValue().asString().replace("\r", "").replace("\n", ""));

					sb.append("\r\n");
				}
				sb.append("\r\n");
				
				try {
					message.connection().write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
					message.connection().write(body);
				}
				catch(Exception e)
				{
					// this can happen because the client closes the connection before the end of the response
					if( code >= 400 ) return;
					else throw e;
				}
				
				if( h.asString("Connection").equalsIgnoreCase("close") )
					message.connection().close();
			}
			catch(Exception e)
			{
				Manager.of(Logger.class).fine(getClass(), e);
				try { message.connection().close(); } catch(Exception x) { /* ignore */ }
			}
		}
	}

	@Override
	protected Class<? extends HttpResponse.Type> defaultTarget() { return HttpResponse.Type.class; }
	@Override
	protected Supplier<? extends HttpResponse.Type> defaultCreator() { return HttpResponse.Type::new; }

	@Override
	public Destination.Template template()
	{
		return super.template()
			.input(new Channel("response")
				.summary("Http response")
				.description("This channel expects a valid http response in input"))
			.creator(Type::new)
			.summary("Http Response")
			.description("Formats and sends an HTTP response to the origin network connection.")
			;
	}
	
	/**
	 * Returns the status code sent for an endpoint response: the code the response map sets, otherwise 204 when
	 * there is no content (null, an empty or null value, or a response map with such a body), otherwise 200.
	 * An empty map or list is content: its JSON representation is sent.
	 * @param response the endpoint response, a value or a response map with {@code isHttpResponse}
	 * @return the code set in the response map, or the default code
	 */
	public static int status(Data response)
	{
		if( response == null ) return 204;
		if( response.isMap() && response.asBool("isHttpResponse") )
		{
			if( response.isNumber("code") ) return response.asInt("code");
			response = response.get("body");
		}
		return !response.isMap() && !response.isList() && response.isEmpty() ? 204 : 200;
	}
	
	/**
	 * Removes the dot-segments of a decoded path (RFC 3986 sec. 5.2.4): a path that starts with {@code /}
	 * comes out without any {@code .} or {@code ..} segment and a {@code ..} never goes above the root.
	 * A path that does not start with {@code /} (an asterisk) is returned unchanged.
	 * @param path the decoded path
	 * @return the path without {@code .} and {@code ..} segments when it starts with {@code /}
	 */
	public static String normalizePath(String path)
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
	 * Builds the target of a redirect to this host (RFC 9110 sec. 10.2.2) from a decoded path and query.
	 * The path is normalized, its leading slashes are collapsed into one so that it is never a network-path
	 * reference to another host, and every character outside the RFC 3986 path characters is percent-encoded
	 * as UTF-8. The escapes the HTTP parser keeps in a decoded path ({@code %2F}, {@code %25}) stay as they are.
	 * The query parameters are percent-encoded.
	 * @param path the decoded path, a {@code /} is added in front when it does not start with one
	 * @param get the query parameters, may be null
	 * @return the path and query, encoded
	 */
	public static String location(String path, Data get)
	{
		path = normalizePath(path.startsWith("/") ? path : "/" + path);
		while( path.startsWith("//") ) path = path.substring(1);
		
		StringBuilder url = new StringBuilder();
		for( int i = 0; i < path.length(); i++ )
		{
			char c = path.charAt(i);
			if( (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || "/-._~!$&'()*+,;=:@".indexOf(c) >= 0 )
				url.append(c);
			else if( c == '%' && i + 2 < path.length() && Character.digit(path.charAt(i+1), 16) >= 0 && Character.digit(path.charAt(i+2), 16) >= 0 )
				url.append(path, i, i + 3);
			else
			{
				int end = Character.isHighSurrogate(c) && i + 1 < path.length() && Character.isLowSurrogate(path.charAt(i+1)) ? i + 2 : i + 1;
				for( byte b : path.substring(i, end).getBytes(StandardCharsets.UTF_8) )
					url.append('%').append(Character.toUpperCase(Character.forDigit((b >> 4) & 0xF, 16))).append(Character.toUpperCase(Character.forDigit(b & 0xF, 16)));
				i = end - 1;
				continue;
			}
			if( c == '%' ) i += 2;
		}
		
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
		return url.toString();
	}
	
	/**
	 * Returns the reason phrase of an HTTP status code (RFC 9110 section 15)
	 * @param code the status code
	 * @return the reason phrase
	 */
	public static String reason(int code)
	{
		switch(code)
		{
			case 100: return "Continue";
			case 101: return "Switching Protocols";
			case 102: return "Processing";
			case 103: return "Early Hints";
			
			case 200: return "OK";
			case 201: return "Created";
			case 202: return "Accepted";
			case 203: return "Non-Authoritative Information";
			case 204: return "No Content";
			case 205: return "Reset Content";
			case 206: return "Partial Content";
			case 207: return "Multi-Status";
			case 208: return "Already Reported";
			case 226: return "IM Used";
			
			case 300: return "Multiple Choices";
			case 301: return "Moved Permanently";
			case 302: return "Found";
			case 303: return "See Other";
			case 304: return "Not Modified";
			case 305: return "Use Proxy";
			case 306: return "Switch Proxy";
			case 307: return "Temporary Redirect";
			case 308: return "Permanent Redirect";
			
			case 400: return "Bad Request";
			case 401: return "Unauthorized";
			case 402: return "Payment Required";
			case 403: return "Forbidden";
			case 404: return "Not Found";
			case 405: return "Method Not Allowed";
			case 406: return "Not Acceptable";
			case 407: return "Proxy Authentication Required";
			case 408: return "Request Timeout";
			case 409: return "Conflict";
			case 410: return "Gone";
			case 411: return "Length Required";
			case 412: return "Precondition Failed";
			case 413: return "Content Too Large";
			case 414: return "URI Too Long";
			case 415: return "Unsupported Media Type";
			case 416: return "Range Not Satisfiable";
			case 417: return "Expectation Failed";
			case 418: return "I'm a teapot";
			case 421: return "Misdirected Request";
			case 422: return "Unprocessable Content";
			case 423: return "Locked";
			case 424: return "Failed Dependency";
			case 425: return "Too Early";
			case 426: return "Upgrade Required";
			case 428: return "Precondition Required";
			case 429: return "Too Many Requests";
			case 431: return "Request Header Fields Too Large";
			case 451: return "Unavailable For Legal Reasons";
			
			case 500: return "Internal Server Error";
			case 501: return "Not Implemented";
			case 502: return "Bad Gateway";
			case 503: return "Service Unavailable";
			case 504: return "Gateway Timeout";
			case 505: return "HTTP Version Not Supported";
			case 506: return "Variant Also Negotiates";
			case 507: return "Insufficient Storage";
			case 508: return "Loop Detected";
			case 510: return "Not Extended";
			case 511: return "Network Authentication Required";
			
			default: return "Status Undefined";
		}
	}
}
