package aeonics.http;

import aeonics.data.Data;
import aeonics.manager.Logger;
import aeonics.manager.Manager;

/**
 * An error that answers the request with an HTTP status.
 * <p>The {@link #code} is the status sent and the {@link #data} the response body. The exception message is the
 * message of the body, or the reason phrase of the code, so that the reason is kept wherever the exception ends up
 * (logs, stack traces, scheduled tasks).</p>
 */
public class HttpException extends RuntimeException
{
	public int code;
	public Data data;
	
	/**
	 * An error with an empty body
	 * @param code the status code
	 */
	public HttpException(int code)
	{
		super(HttpResponse.reason(code));
		this.code = code;
		this.data = Data.empty();
	}
	
	/**
	 * An error with the body {@code {"error": {"code": code, "message": message}}}
	 * @param code the status code
	 * @param message the message for the client
	 */
	public HttpException(int code, String message)
	{
		super(message == null ? HttpResponse.reason(code) : message);
		this.code = code;
		this.data = Data.map().put("error", Data.map().put("code", code).put("message", message));
	}
	
	/**
	 * An error with the given body
	 * @param code the status code
	 * @param data the response body
	 */
	public HttpException(int code, Data data)
	{
		super(data != null && data.isMap() && data.get("error").isMap() && !data.get("error").isEmpty("message")
			? data.get("error").asString("message") : HttpResponse.reason(code));
		this.code = code;
		this.data = data;
	}
	
	/**
	 * An error caused by an internal exception. The cause is internal: the body only carries the reason phrase of the
	 * code and the cause stays attached for the logs. At the most verbose log level ({@link Logger#ALL}), a deliberate
	 * debugging setting, the body also carries the message and the full stack trace of the cause.
	 * @param code the status code
	 * @param cause the internal exception
	 */
	public HttpException(int code, Exception cause)
	{
		super(HttpResponse.reason(code), cause);
		this.code = code;
		Data error = Data.map().put("code", code).put("message", HttpResponse.reason(code));
		if( Manager.of(Logger.class).level() <= Logger.ALL )
		{
			if( cause != null && cause.getMessage() != null ) error.put("message", cause.getMessage());
			Data stack = Data.list();
			for( Throwable x = cause; x != null; x = x.getCause() )
			{
				for( StackTraceElement e : x.getStackTrace() )
					stack.add(e.toString());
				
				if( x.getCause() != null )
					stack.add("Caused by " + x.getCause());
			}
			error.put("stack", stack);
		}
		this.data = Data.map().put("error", error);
	}
	
	@Override
	public String toString() { return getClass().getSimpleName() + ": " + code + " " + getMessage(); }
}
