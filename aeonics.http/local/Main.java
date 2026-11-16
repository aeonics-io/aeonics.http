package local;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;

import aeonics.Plugin;
import aeonics.data.Data;
import aeonics.entity.Flow;
import aeonics.entity.Queue;
import aeonics.entity.Step;
import aeonics.entity.Step.Action;
import aeonics.entity.Step.Destination;
import aeonics.entity.Step.Origin;
import aeonics.entity.Storage;
import aeonics.entity.security.Policy;
import aeonics.entity.security.Role;
import aeonics.entity.security.Rule;
import aeonics.http.Endpoint;
import aeonics.http.Endpoint.Rest;
import aeonics.http.HttpException;
import aeonics.http.HttpServer;
import aeonics.http.Router;
import aeonics.http.HttpResponse;
import aeonics.http.filter.CorsFilter;
import aeonics.http.filter.GzipFilter;
import aeonics.http.filter.HeadersFilter;
import aeonics.http.filter.HttpsFilter;
import aeonics.http.filter.OptionsMethodFilter;
import aeonics.http.protocol.Http1;
import aeonics.manager.Config;
import aeonics.manager.Lifecycle;
import aeonics.manager.Manager;
import aeonics.manager.Timeout;
import aeonics.template.Factory;
import aeonics.template.Parameter;
import aeonics.manager.Lifecycle.Phase;
import aeonics.manager.Logger;
import aeonics.util.Snapshotable.SnapshotMode;
import aeonics.util.Tuples.Tuple;

public class Main extends Plugin
{
	/** where the default HTTPS server reads its certificate chain, relative to the working directory, named as certbot does */
	private static final String DEFAULT_CERTIFICATE = "crt/fullchain.pem";
	/** where the default HTTPS server reads its private key, relative to the working directory, named as certbot does */
	private static final String DEFAULT_KEY = "crt/privkey.pem";
	
	public String summary() { return "Http v1.0.0"; }
	public String description() { return "Aeonics HTTP Transport"; }
	
	public void start()
	{
		Lifecycle.on(Phase.LOAD, this::onLoad);
		Lifecycle.on(Phase.CONFIG, this::onConfig);
		Lifecycle.on(Phase.RUN, this::onRun);
		Lifecycle.after(Phase.RUN, this::onAfterRun);
	}
	
	private void onLoad()
	{
		Factory.add(new Router());
		Factory.add(new Endpoint.File());
		Factory.add(new Endpoint.Websocket());
		Factory.add(new CorsFilter());
		Factory.add(new GzipFilter());
		Factory.add(new HeadersFilter());
		Factory.add(new HttpsFilter());
		Factory.add(new OptionsMethodFilter());
		Factory.add(new HttpServer());
		Factory.add(new HttpResponse());
	}
	
	private void onConfig()
	{
		Config c = Manager.of(Config.class);
		
		c.declare(HttpServer.class, new Parameter("defaulttlscertificate")
			.summary("Default HTTPS certificate")
			.description("The certificate of the default HTTPS server: the path to a PEM file (recommended), a storage URL, or the PEM-encoded content itself. "
				+ "A file is checked again regularly, so it can be renewed in place (a symbolic link updated by certbot, for one). "
				+ "When both are left to their default files and neither exists, a self-signed pair is generated into them; "
				+ "a file given explicitly must exist. "
				+ "This is only applied when the default HTTP server is initialized.")
			.format(Parameter.Format.TEXT)
			.optional(true)
			.defaultValue(DEFAULT_CERTIFICATE));
		c.declare(HttpServer.class, new Parameter("defaulttlsprivate")
			.summary("Default HTTPS private key")
			.description("The private key of the default HTTPS server: the path to a PEM file (recommended), a storage URL, or the PEM-encoded content itself. "
				+ "A file is checked again regularly, so it can be renewed in place. "
				+ "When both are left to their default files and neither exists, a self-signed pair is generated into them; "
				+ "a file given explicitly must exist. "
				+ "This config value is not written to snapshots. A file path keeps the key itself out of them; inline content is kept by the server "
				+ "and is written to snapshots, so prefer a file. This is only applied when the default HTTP server is initialized.")
			.format(Parameter.Format.TEXT)
			.optional(true)
			.snapshotable(false)
			.defaultValue(DEFAULT_KEY));
		c.declare(HttpServer.class, new Parameter("defaulthttpport")
			.summary("Default HTTP port")
			.description("The port number to use for the default HTTP server.")
			.format(Parameter.Format.NUMBER)
			.optional(true)
			.defaultValue(80));
		c.declare(HttpServer.class, new Parameter("forcehttps")
			.summary("Force HTTPS")
			.description("If true, the default HTTP server redirects all requests to HTTPS, except the '/.well-known/' path needed to issue certificates."
					+ " If false, the default HTTP server only serves the '/.well-known/' path and answers 404 otherwise."
					+ " This is only applied when the default HTTP server is initialized: changing it afterwards has no effect,"
					+ " the 'Force HTTPS filter' and the HTTP router path must then be changed instead.")
			.format(Parameter.Format.BOOLEAN)
			.rule(Parameter.Rule.BOOLEAN)
			.optional(true)
			.defaultValue(true));
		c.declare(HttpServer.class, new Parameter("defaulthttpsport")
			.summary("Default HTTPS port")
			.description("The port number to use for the default HTTPS server.")
			.format(Parameter.Format.NUMBER)
			.optional(true)
			.defaultValue(443));
		c.declare(HttpServer.class, new Parameter("defaultwebroot")
			.summary("Default web root directory")
			.description("The directory where file content will be served from. It is required: an empty or blank directory is refused.")
			.format(Parameter.Format.TEXT)
			.min(1)
			.rule(Parameter.Rule.NOT_BLANK)
			.defaultValue("www"));
		c.declare(HttpServer.class, new Parameter("defaultaddress")
			.summary("Default HTTP listening IP address")
			.description("The IP address the default HTTP server will listen to. IPv4 or IPv6 can be specified depending on the system capabilities.")
			.format(Parameter.Format.TEXT)
			.optional(true)
			.defaultValue("0.0.0.0"));
		c.declare(HttpServer.class, new Parameter("initialized")
			.summary("Default HTTP server has been initialized")
			.description("This parameter defines if the default HTTP server has already been initialized (true) or if it should done when starting the run phase (false)."
					+ " This is normally set by the system to detect an initial snapshot.")
			.format(Parameter.Format.BOOLEAN)
			.rule(Parameter.Rule.BOOLEAN)
			.optional(true)
			.defaultValue(false));
	}

	private boolean hasDefaultHttpSetup = false;
	private void onRun()
	{
		// one tracker times the requests of every HTTP/1 connection
		Manager.of(Timeout.class).watch(Http1.deadlines);
		
		new Endpoint.Rest() { }
			.template()
			.returns("This endpoint returns {\"success\": true}.")
			.summary("Test endpoint")
			.description("This endpoint returns the same response all the time. If this endpoint responds, it means that the system is up and running.")
			.create()
			.<Rest.Type>cast()
			.process(() -> Data.map().put("success", true))
			.url("/api/ping")
			.method("GET");
			
		new Endpoint.Websocket().template()
			.create()
			.<Endpoint.Websocket.Type>cast()
			.before((data, user) -> { if( !user.hasRole(Role.SUPERADMIN) ) throw new HttpException(403); })
			.url("/api/ws");
		
		hasDefaultHttpSetup = Manager.of(Config.class).get(HttpServer.class, "initialized").asBool();
		if( hasDefaultHttpSetup ) return;
		Manager.of(Config.class).set(HttpServer.class, "initialized", true);
		
		Policy.Type policy = new Policy.Allow().template().create(Data.map().put("parameters", Data.map().put("scope", "http")));
		policy.name("Allow http for everyone by default");
		policy.addRelation("rule", new Rule.MatchAll().template().create().name("Everyone"));
		
		new CorsFilter().template().create().name("CORS Filter");
		new GzipFilter().template().create().name("GZIP Filter");
		new HeadersFilter().template().create().name("Custom headers filter");
		new OptionsMethodFilter().template().create().name("Options method filter");

		// create the default http and https server
		
		Destination.Type response = new HttpResponse().template().create().name("Http responder");
		Flow.Type flow = Factory.of(Flow.class).get(Flow.class).create()
			.step(response, 4, 2)
			.name("Http")
			.parameter("notes", "This data flow regroups the http server and routing entities.")
			;
		
		createHttpsServer(flow, response);
		createHttpServer(flow, response);
	}
	
	private void createHttpsServer(Flow.Type flow, Destination.Type response)
	{
		Config c = Manager.of(Config.class);
		int port = c.get(HttpServer.class, "defaulthttpsport").asInt();
		if( port <= 0 || port > 65535 )
		{
			Manager.of(Logger.class).warning(HttpServer.class, "Default HTTPS instance disabled because of invalid port");
			return;
		}
		
		Action.Type router = Factory.of(Step.class).get(Router.class).create(
				Data.map().put("id", "10000000-1b00000000000000").put("parameters", Data.map().put("allfilters", true).put("allendpoints", true)))
			.name("Default router")
			.<Action.Type>cast()
			.link("response", response, "response");
		
		Action.Type queue = Factory.of(Step.class).get(Queue.class)
			.create()
			.name("Buffer queue")
			.<Action.Type>cast()
			.link("data", router, "request");
		
		// the server keeps the file paths, never their content: the key stays out of snapshots and the server reads the
		// files again when they change. A PEM value given inline and a storage URL are kept as they are. This runs once,
		// when the server is created: a restored server keeps its paths and nothing is generated for it.
		String crt = c.get(HttpServer.class, "defaulttlscertificate").asString().trim();
		String key = c.get(HttpServer.class, "defaulttlsprivate").asString().trim();
		if( crt.isEmpty() ) crt = DEFAULT_CERTIFICATE;
		if( key.isEmpty() ) key = DEFAULT_KEY;
		
		// only the default files are generated: a path given explicitly and missing is a mistake to report, not to fill
		boolean defaults = crt.equals(DEFAULT_CERTIFICATE) && key.equals(DEFAULT_KEY);
		boolean crtFile = !crt.startsWith("-----BEGIN ") && !crt.startsWith("storage://");
		boolean keyFile = !key.startsWith("-----BEGIN ") && !key.startsWith("storage://");
		if( crtFile ) crt = Paths.get(crt).toAbsolutePath().toString();
		if( keyFile ) key = Paths.get(key).toAbsolutePath().toString();
		
		if( defaults && !Files.exists(Paths.get(crt)) && !Files.exists(Paths.get(key)) )
		{
			Tuple<Data, Data> t = generateSelfSignedCertificate();
			try
			{
				write(Paths.get(crt), t.a.asString(), false);
				write(Paths.get(key), t.b.asString(), true);
				Manager.of(Logger.class).info(HttpServer.class, "Self-signed HTTPS certificate written to {} and its private key to {}", crt, key);
			}
			catch(Exception e)
			{
				Manager.of(Logger.class).severe(HttpServer.class, "Default HTTPS instance disabled: the self-signed certificate could not be written to {} and {}", crt, key);
				Manager.of(Logger.class).fine(HttpServer.class, e);
				return;
			}
		}
		else
		{
			if( crtFile && !Files.isRegularFile(Paths.get(crt)) )
				Manager.of(Logger.class).severe(HttpServer.class, "The certificate file {} does not exist: the default HTTPS server cannot start without it", crt);
			if( keyFile && !Files.isRegularFile(Paths.get(key)) )
				Manager.of(Logger.class).severe(HttpServer.class, "The private key file {} does not exist: the default HTTPS server cannot start without it", key);
		}
		
		Data address = c.get(HttpServer.class, "defaultaddress");
		
		Origin.Type origin = new HttpServer().template().create(Data.map().put("parameters", Data.map()
			.put("address", address)
			.put("port", port)
			.put("certificate", crt)
			.put("key", key)))
			.link("request", queue, "data")
			.name("Https Server");
		
		flow.step(origin, 0, 1).step(queue, 1, 1).step(router, 2, 1);
	}
	
	private void createHttpServer(Flow.Type flow, Destination.Type response)
	{
		Config c = Manager.of(Config.class);
		int port = c.get(HttpServer.class, "defaulthttpport").asInt();
		if( port <= 0 || port > 65535 )
		{
			Manager.of(Logger.class).warning(HttpServer.class, "Default HTTP instance disabled because of invalid port");
			return;
		}
		
		// when forcing https, the router must see every path so that the https filter can redirect it.
		// The filter is linked explicitly: removing it exposes all endpoints in plain http.
		boolean forceHttps = c.get(HttpServer.class, "forcehttps").asBool();
		Action.Type router = Factory.of(Step.class).get(Router.class).create(
				Data.map().put("id", "10000000-1c00000000000000").put("parameters", Data.map()
					.put("allfilters", !forceHttps)
					.put("allendpoints", true)
					.put("path", forceHttps ? "#" : "/.well-known/#")
					.put("strict", true)))
			.name("Limited router")
			.<Action.Type>cast()
			.link("response", response, "response");
		if( forceHttps )
			router.addRelation("filters", new HttpsFilter().template().create().name("Force HTTPS filter"));
		
		Action.Type queue = Factory.of(Step.class).get(Queue.class)
			.create(Data.map().put("parameters", Data.map().put("concurrency", 1).put("limit", 50)))
			.name("Limited queue")
			.<Action.Type>cast()
			.link("data", router, "request");
		
		Data address = c.get(HttpServer.class, "defaultaddress");
		
		Origin.Type origin = new HttpServer().template().create(Data.map().put("parameters", Data.map()
			.put("address", address)
			.put("port", port)))
			.link("request", queue, "data")
			.name("Http Server");
		
		flow.step(origin, 0, 3).step(queue, 1, 3).step(router, 2, 3);
	}
	
	private void onAfterRun()
	{
		// The storage endpoint is slow to lookup because it
		// must access the filesystem. When the router looks up the
		// requested path, we should check this one last so that any other
		// endpoint is fast to find.
		// Therefore, we declare the endpoint here so that it is more likely to be last
		// in the registry iterator.
		new Endpoint.File().template().create()
			.snapshotMode(SnapshotMode.NONE).internal(true)
			.addRelation("storage", new Storage.File()
				.template()
				.create(Data.map().put("parameters", Data.map().put("root", Manager.of(Config.class).get(HttpServer.class, "defaultwebroot"))))
				.snapshotMode(SnapshotMode.NONE).internal(true)
				.name("Web root storage"));
	}
	
	/**
	 * Writes a PEM file, creating its folder. A private key file is readable by its owner only, where the file system
	 * supports it.
	 * @param path the file path
	 * @param content the PEM content
	 * @param secret whether the file holds a private key
	 * @throws IOException if the file cannot be written
	 */
	private static void write(Path path, String content, boolean secret) throws IOException
	{
		if( path.getParent() != null ) Files.createDirectories(path.getParent());
		if( secret && FileSystems.getDefault().supportedFileAttributeViews().contains("posix") )
			Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
		Files.write(path, content.getBytes(StandardCharsets.US_ASCII));
	}
	
	private Tuple<Data, Data> generateSelfSignedCertificate()
	{
		long start = System.currentTimeMillis();
		Manager.of(Logger.class).info(HttpServer.class, "Generating self-signed HTTPS certificate...");
		try
		{
			Tuple<Data, Data> t = DirtySelfSignedCertificateGenerator.generate("localhost");
			Manager.of(Logger.class).info(HttpServer.class, "Certificate generation completed in {}ms", System.currentTimeMillis()-start);
			return t;
		}
		catch(Exception e)
		{
			Manager.of(Logger.class).severe(HttpServer.class, e);
			throw new RuntimeException("Certificate generation failed");
		}
	}
}
