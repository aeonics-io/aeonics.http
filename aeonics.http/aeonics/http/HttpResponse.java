package aeonics.http;

import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

import aeonics.data.Data;
import aeonics.entity.Message;
import aeonics.entity.Step.Destination;
import aeonics.http.protocol.HttpProtocol;
import aeonics.manager.Logger;
import aeonics.manager.Manager;
import aeonics.template.Channel;
import aeonics.util.StringUtils;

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
				// an encoded body is already the octets to send, one char per octet
				String mime = c.asString("mime");
				byte[] body;
				if( header(h, "Content-Encoding").isEmpty() )
				{
					body = bytes(c.asString("body"), mime);
					mime = contentType(mime, c.asString("body"));
				}
				else
					body = c.asString("body").getBytes(StandardCharsets.ISO_8859_1);
				// the mime is the one source of the Content-Type, the body the one source of the Content-Length
				removeHeader(h, "Content-Length");
				removeHeader(h, "Content-Type");
				h.put("Content-Length", body.length);
				if( body.length > 0 )
					h.put("Content-Type", mime);
				
				code = c.asInt("code");
				
				StringBuilder sb = new StringBuilder(768);
				
				// STATUS LINE: the server answers in the version it implements, whatever the request version
				sb.append("HTTP/1.1 ");
				sb.append(code);
				sb.append(' ');
				// Sanitize the status text (remove CR/LF to prevent response splitting)
				sb.append(c.asString("status").replace("\r", "").replace("\n", ""));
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
				
				if( hasToken(header(h, "Connection"), "close") )
					message.connection().close();
				else
				{
					// the protocol processes the next request on the connection once this one is answered
					HttpProtocol p = HttpProtocol.of(message.connection());
					if( p != null ) p.responded(message);
				}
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
	 * Returns the charset declared or assumed for a media type: the charset its {@code charset} parameter names,
	 * whatever the type, when it is supported. Otherwise a text type ({@code text/*}, JSON, JavaScript, XML, or a
	 * {@code +json} or {@code +xml} type) is assumed to be UTF-8, and any other type raw octets, one char per octet
	 * (ISO-8859-1).
	 * @param mime the media type, with its parameters
	 * @return the charset of the type
	 */
	private static Charset charset(String mime)
	{
		Charset declared = declared(mime);
		if( declared != null ) return declared;
		return isText(mime) ? StandardCharsets.UTF_8 : StandardCharsets.ISO_8859_1;
	}
	
	/**
	 * Returns the charset the {@code charset} parameter of a media type names, if it is supported
	 * @param mime the media type, with its parameters
	 * @return the declared charset, or null if none is declared or it is not supported
	 */
	private static Charset declared(String mime)
	{
		String name = parameter(mime, "charset");
		return supported(name) ? Charset.forName(name) : null;
	}
	
	/**
	 * Returns the octets sent for a body of this media type. A body declared in a charset other than UTF-8 is
	 * encoded in it, whatever its type: the endpoint knows what its characters mean, so binary octets declared in
	 * such a charset ({@code image/png; charset=UTF-16}) are encoded again. Otherwise a body holding a char
	 * above U+00FF is characters, which no octet holds, and is encoded in UTF-8 so that none is lost; any other body
	 * is already octets, one char per octet (file content read as ISO-8859-1), and is sent as is, never encoded twice.
	 * @param body the body
	 * @param mime the media type, with its parameters
	 * @return the octets to send
	 */
	public static byte[] bytes(String body, String mime)
	{
		Charset declared = declared(mime);
		if( declared != null && !declared.equals(StandardCharsets.UTF_8) ) return body.getBytes(declared);
		return body.getBytes(hasWideChar(body) ? StandardCharsets.UTF_8 : StandardCharsets.ISO_8859_1);
	}
	
	/**
	 * Returns the Content-Type to send for a body of this media type. A type that is not text is returned as
	 * declared: it gets no charset it did not declare, and the charset it declares is the endpoint's, sent as is even
	 * when it is not supported or does not describe the octets. A text type declared in a charset other than UTF-8
	 * keeps it. Otherwise a text type says {@code charset=UTF-8} when the octets sent are UTF-8 text (encoded from
	 * chars, or already UTF-8 octets), and names no charset when they are other octets, whose encoding is unknown.
	 * @param mime the media type, with its parameters
	 * @param body the body
	 * @return the Content-Type value
	 */
	public static String contentType(String mime, String body)
	{
		if( !isText(mime) ) return mime;
		if( !charset(mime).equals(StandardCharsets.UTF_8) ) return mime;
		boolean utf8 = hasWideChar(body) || StringUtils.isUtf8(body);
		
		// the charset parameter is set from what is sent: dropped, then named when the octets are UTF-8
		StringBuilder type = new StringBuilder();
		for( String part : mime.split(";") )
		{
			int equal = part.indexOf('=');
			if( equal > 0 && part.substring(0, equal).strip().equalsIgnoreCase("charset") ) continue;
			if( type.length() > 0 ) type.append(';');
			type.append(part);
		}
		return utf8 ? type.append("; charset=UTF-8").toString() : type.toString();
	}
	
	/**
	 * Checks whether a body holds a char above U+00FF: it is then characters, not octets
	 * @param body the body
	 * @return true if a char is above U+00FF
	 */
	private static boolean hasWideChar(String body)
	{
		for( int i = 0; i < body.length(); i++ ) if( body.charAt(i) > 0xFF ) return true;
		return false;
	}
	
	/**
	 * Checks whether a charset name is present, well-formed and supported
	 * @param name the charset name, may be null
	 * @return true if the charset can be used
	 */
	private static boolean supported(String name)
	{
		try { return name != null && Charset.isSupported(name); }
		catch(IllegalArgumentException e) { return false; }
	}
	
	/**
	 * Returns a media type without its parameters, in lowercase
	 * @param mime the media type, with its parameters
	 * @return the type and subtype in lowercase
	 */
	public static String baseType(String mime)
	{
		int semicolon = mime.indexOf(';');
		return (semicolon < 0 ? mime : mime.substring(0, semicolon)).strip().toLowerCase(Locale.ROOT);
	}
	
	/**
	 * Checks whether a media type is text: {@code text/*}, {@code application/json}, {@code application/javascript},
	 * {@code application/xml}, or any type with the {@code +json} or {@code +xml} structured syntax suffix
	 * (RFC 6839), such as {@code application/problem+json} or {@code image/svg+xml}
	 * @param mime the media type, with its parameters
	 * @return true if the body is text
	 */
	public static boolean isText(String mime)
	{
		String type = baseType(mime);
		return type.startsWith("text/") || type.equals("application/json") || type.equals("application/javascript")
			|| type.equals("application/xml") || type.endsWith("+json") || type.endsWith("+xml");
	}
	
	/**
	 * Returns a parameter of a media type, unquoted, or null if it is absent
	 * @param mime the media type, with its parameters
	 * @param name the parameter name, case-insensitive
	 * @return the parameter value or null
	 */
	private static String parameter(String mime, String name)
	{
		String[] parts = mime.split(";");
		for( int i = 1; i < parts.length; i++ )
		{
			int equal = parts[i].indexOf('=');
			if( equal > 0 && parts[i].substring(0, equal).strip().equalsIgnoreCase(name) )
			{
				String value = parts[i].substring(equal + 1).strip();
				if( value.length() > 1 && value.startsWith("\"") && value.endsWith("\"") ) value = value.substring(1, value.length() - 1);
				return value;
			}
		}
		return null;
	}
	
	/**
	 * Returns whether the connection of a request persists after its response (RFC 9112 sec. 9.3): not when the
	 * request lists {@code close} in its {@code Connection} header; otherwise an HTTP/1.1 connection persists, and an
	 * HTTP/1.0 one only when the request lists {@code keep-alive}
	 * @param request the request content
	 * @return false if the connection is to be closed after the response
	 */
	public static boolean persistent(Data request)
	{
		String connection = request.isMap("headers") ? request.get("headers").asString("connection") : "";
		if( hasToken(connection, "close") ) return false;
		// a request without a version is not read from a client: it is not an HTTP/1.0 one
		double version = request.asDouble("version");
		if( version == 0 || version >= 1.1 ) return true;
		return hasToken(connection, "keep-alive");
	}
	
	/**
	 * Checks whether a comma-separated header value lists a token, whatever its case
	 * @param value the header value
	 * @param token the token
	 * @return true if the value lists the token
	 */
	public static boolean hasToken(String value, String token)
	{
		for( String t : value.split(",") )
			if( t.strip().equalsIgnoreCase(token) ) return true;
		return false;
	}
	
	/**
	 * Returns the value of a response header, whatever the case of its name (RFC 9110 sec. 5.1). Several fields
	 * with that name, and the elements of a list value, are joined with {@code ", "} as they are sent.
	 * @param headers the response headers
	 * @param name the header name
	 * @return the value, empty if the header is absent
	 */
	public static String header(Data headers, String name)
	{
		StringBuilder value = new StringBuilder();
		for( Map.Entry<String, Data> h : headers.entrySet() )
		{
			if( !h.getKey().equalsIgnoreCase(name) ) continue;
			if( h.getValue().isList() )
			{
				for( Data v : h.getValue() )
					if( !v.isEmpty() ) value.append(value.length() > 0 ? ", " : "").append(v.asString());
			}
			else if( !h.getValue().isEmpty() )
				value.append(value.length() > 0 ? ", " : "").append(h.getValue().asString());
		}
		return value.toString();
	}
	
	/**
	 * Removes a response header, whatever the case of its name (RFC 9110 sec. 5.1)
	 * @param headers the response headers
	 * @param name the header name
	 */
	public static void removeHeader(Data headers, String name)
	{
		List<String> keys = new ArrayList<>();
		for( Map.Entry<String, Data> h : headers.entrySet() )
			if( h.getKey().equalsIgnoreCase(name) ) keys.add(h.getKey());
		for( String key : keys ) headers.remove(key);
	}
	
	/**
	 * Adds a request header name to the {@code Vary} list of a response (RFC 9110 sec. 12.5.5): a cache may then
	 * reuse the response only for a request with the same value of that header. A name already listed is not
	 * repeated, and {@code Vary: *} already covers every name.
	 * @param headers the response headers
	 * @param name the request header name the response depends on
	 */
	public static void vary(Data headers, String name)
	{
		String vary = header(headers, "Vary").strip();
		for( String v : vary.split(",") )
			if( v.strip().equals("*") || v.strip().equalsIgnoreCase(name) ) return;
		removeHeader(headers, "Vary");
		headers.put("Vary", vary.isEmpty() ? name : vary + ", " + name);
	}
	
	/**
	 * Checks that a value is a valid host, with an optional port (the Host header, the authority of a URL).
	 * <p>The host is a host name, an IPv4 address or an IPv6 address between brackets. A host name is made of labels
	 * of 1 to 63 letters, digits, {@code -} and {@code _}, a label does not start or end with {@code -}, the name has
	 * at most 253 characters and may end with a dot. An international name is in its ASCII form ({@code xn--}).
	 * The port, when present, is 1 to 65535.</p>
	 * @param value the host and optional port
	 * @return true if the value is a valid host
	 */
	public static boolean isHost(String value)
	{
		if( value == null || value.isEmpty() ) return false;
		String host = value;
		int end = value.startsWith("[") ? value.indexOf(']') + 1 : value.indexOf(':');
		if( end > 0 && end < value.length() )
		{
			if( value.charAt(end) != ':' || !isPort(value.substring(end + 1)) ) return false;
			host = value.substring(0, end);
		}
		else if( end == 0 ) return false;
		
		if( host.startsWith("[") ) return isIPv6(host);
		return isHostName(host, false);
	}
	
	/**
	 * Checks that a value is a valid host pattern (the virtual host of a router): a host as {@link #isHost(String)}
	 * describes it without its port, in which a label may also be or hold the wildcards {@code *}, {@code +} and
	 * {@code #}, and which may start with {@code !} to invert it.
	 * @param value the host pattern
	 * @return true if the value is a valid host pattern
	 */
	public static boolean isHostPattern(String value)
	{
		if( value == null || value.isEmpty() ) return false;
		if( value.startsWith("!") ) value = value.substring(1);
		if( value.startsWith("[") ) return isIPv6(value);
		return isHostName(value, true);
	}
	
	private static boolean isPort(String port)
	{
		// leading zeros are allowed (RFC 3986 port = *DIGIT), the value is what counts
		if( port.isEmpty() || !StringUtils.isDigit(port) ) return false;
		port = port.replaceFirst("^0+(?=.)", "");
		return port.length() <= 5 && Integer.parseInt(port) >= 1 && Integer.parseInt(port) <= 65535;
	}
	
	private static boolean isIPv6(String host)
	{
		if( host.length() < 4 || !host.startsWith("[") || !host.endsWith("]") ) return false;
		String address = host.substring(1, host.length() - 1);
		if( address.indexOf(':') < 0 ) return false;
		for( int i = 0; i < address.length(); i++ )
		{
			char c = address.charAt(i);
			if( !(c >= '0' && c <= '9') && !(c >= 'a' && c <= 'f') && !(c >= 'A' && c <= 'F') && c != ':' && c != '.' ) return false;
		}
		// a bracketed literal is parsed as an address, never resolved
		try { return java.net.InetAddress.getByName(host) != null; }
		catch(Exception e) { return false; }
	}
	
	private static boolean isHostName(String host, boolean pattern)
	{
		if( host.endsWith(".") ) host = host.substring(0, host.length() - 1);
		if( host.isEmpty() || host.length() > 253 ) return false;
		
		String[] labels = host.split("\\.", -1);
		boolean digits = true;
		for( String label : labels )
		{
			if( label.isEmpty() || label.length() > 63 ) return false;
			boolean wildcard = false;
			for( int i = 0; i < label.length(); i++ )
			{
				char c = label.charAt(i);
				if( pattern && (c == '*' || c == '+' || c == '#') ) { wildcard = true; continue; }
				if( !(c >= 'a' && c <= 'z') && !(c >= 'A' && c <= 'Z') && !(c >= '0' && c <= '9') && c != '-' && c != '_' ) return false;
				if( c < '0' || c > '9' ) digits = false;
			}
			if( !wildcard && (label.startsWith("-") || label.endsWith("-")) ) return false;
			if( wildcard ) digits = false;
		}
		
		// a name made of digits only is an IPv4 address: four decimal octets without leading zeros (RFC 3986 dec-octet),
		// a leading zero would be read as octal by browsers
		if( digits )
		{
			if( labels.length != 4 ) return false;
			for( String label : labels )
				if( label.length() > 3 || (label.length() > 1 && label.charAt(0) == '0') || Integer.parseInt(label) > 255 ) return false;
		}
		return true;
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
