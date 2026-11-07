package aeonics.http.filter;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.function.Supplier;
import java.util.zip.GZIPOutputStream;

import aeonics.data.Data;
import aeonics.entity.Message;
import aeonics.http.Filter;
import aeonics.http.HttpResponse;
import aeonics.manager.Logger;
import aeonics.manager.Manager;
import aeonics.template.Template;

public class GzipFilter extends Filter
{
	private static class Type extends Filter.Response
	{
		public Data filter(Message request, Data response)
		{
			Data response_headers = response.get("headers");
			
			if( !HttpResponse.header(response_headers, "Content-Encoding").isEmpty() )
				return null;
			
			String mime = response.asString("mime");
			
			// we consider that image, audio and video are already compressed. So GZIP them would make it worse 
			String type = mime.toLowerCase(Locale.ROOT);
			if( type.startsWith("image") || type.startsWith("audio") || type.startsWith("video") )
				return null;
			
			// the octets HttpResponse would send, so that decompressing gives them back
			Charset charset = HttpResponse.charset(mime);
			byte[] body = response.asString("body").getBytes(charset);
			
			// small content might produce larger output
			if( body.length < 150 )
				return null;
			
			// from here on, whether the body is compressed depends on the request Accept-Encoding
			HttpResponse.vary(response_headers, "Accept-Encoding");
			if( !acceptsGzip(request.content().get("headers").asString("accept-encoding")) )
				return null;
			
			try ( ByteArrayOutputStream zipped = new ByteArrayOutputStream(body.length / 2) )
			{
				try ( GZIPOutputStream g = new GZIPOutputStream(zipped, body.length / 2) )
				{
					g.write(body);
					g.finish();
					response.put("body", new String(zipped.toByteArray(), StandardCharsets.ISO_8859_1));
					// the decompressed body is in that charset, the Content-Type keeps saying so
					response.put("mime", HttpResponse.contentType(mime));
					response_headers.put("Content-Encoding", "gzip");
				}
			}
			catch(Exception e)
			{
				Manager.of(Logger.class).fine(getClass(), e);
			}
			
			return null;
		}
		
		/**
		 * Checks whether an Accept-Encoding value accepts gzip (RFC 9110 sec. 12.5.3): {@code gzip} or its alias
		 * {@code x-gzip}, or {@code *} when gzip is not listed, with a quality other than 0. A quality that does not
		 * follow the qvalue grammar refuses the coding.
		 * @param accept the Accept-Encoding value
		 * @return true if gzip is accepted
		 */
		private static boolean acceptsGzip(String accept)
		{
			Boolean any = null;
			for( String coding : accept.split(",") )
			{
				String[] parts = coding.split(";");
				String name = parts[0].strip();
				boolean accepted = true;
				for( int i = 1; i < parts.length; i++ )
				{
					String p = parts[i].strip();
					if( p.length() > 1 && (p.charAt(0) == 'q' || p.charAt(0) == 'Q') && p.substring(1).strip().startsWith("=") )
					{
						// qvalue = ( "0" [ "." 0*3DIGIT ] ) / ( "1" [ "." 0*3("0") ] )
						String q = p.substring(1).strip().substring(1).strip();
						accepted = q.matches("1(\\.0{0,3})?") || (q.matches("0(\\.[0-9]{0,3})?") && q.matches(".*[1-9].*"));
					}
				}
				if( name.equalsIgnoreCase("gzip") || name.equalsIgnoreCase("x-gzip") ) return accepted;
				if( name.equals("*") ) any = accepted;
			}
			return any != null && any;
		}
	}
	
	protected Class<? extends GzipFilter.Type> defaultTarget() { return GzipFilter.Type.class; }
	protected Supplier<? extends GzipFilter.Type> defaultCreator() { return GzipFilter.Type::new; }

	@Override
	public Template<? extends Filter.Type> template()
	{
		return super.template()
			.summary("GZip")
			.description("Compresses the HTTP response if the client supports it. Media content (images, music, video) are not compressed because it is not worth it.");
	}
}
