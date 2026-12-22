package io.github.chelin1974.spanhome.homekit;

import io.github.hapjava.server.HomekitWebHandler;
import io.github.hapjava.server.impl.http.HomekitClientConnection;
import io.github.hapjava.server.impl.http.HomekitClientConnectionFactory;
import io.github.hapjava.server.impl.http.HttpMethod;
import io.github.hapjava.server.impl.http.HttpRequest;
import io.github.hapjava.server.impl.http.HttpResponse;
import io.github.hapjava.server.impl.http.impl.BinaryHandler;
import io.github.hapjava.server.impl.http.impl.HttpResponseEncoderAggregate;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpRequestDecoder;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.concurrent.DefaultEventExecutorGroup;
import io.netty.util.concurrent.EventExecutorGroup;
import io.netty.util.concurrent.GlobalEventExecutor;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The HomeKit accessory server: HAP-Java's Netty front end, with every connection accounted for.
 *
 * <p>This does what HAP-Java's {@code HomekitHttpServer} does - the same pipeline, the same
 * {@link BinaryHandler} for the encrypted session after pair-verify, the same options - with
 * two differences:
 *
 * <ol>
 *   <li>Each connection reports to {@link HomeKitSessions}: when it opens, completes
 *       pair-verify and closes, and how each request went. HAP-Java's own handler logs these
 *       at TRACE only, so after a "not responding" episode there was nothing to read.
 *   <li>A closed connection is {@linkplain HomekitClientConnection#close() closed} in HAP-Java
 *       too. HAP-Java 2.0.7's handler never does this, so every hub that ever disconnected
 *       stayed in its subscription manager, and every characteristic change was offered to
 *       each dead connection for the life of the process.
 * </ol>
 *
 * <p>HAP-Java's handler, request adapter and response builder are package-private, which is
 * why their few lines are restated here rather than reused. Netty's per-frame
 * {@code LoggingHandler}, which HAP-Java installs at INFO, is left out.
 */
public final class TrackedHomekitHttpServer implements HomekitWebHandler {

  private static final Logger log = LoggerFactory.getLogger(TrackedHomekitHttpServer.class);

  /** HAP-Java's limit on a request body. */
  private static final int MAX_REQUEST_BYTES = 1_000_000;

  private static final String HTTP_HANDLER = "http";
  private static final HttpVersion EVENT_VERSION = new HttpVersion("EVENT", 1, 0, true);

  private final InetAddress address;
  private final int port;
  private final int threads;
  private final HomeKitSessions sessions;

  private EventLoopGroup boss;
  private EventLoopGroup workers;
  private EventExecutorGroup blocking;
  private final ChannelGroup channels = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);

  /**
   * @param threads threads for request handling, which may block on a characteristic's value;
   *     HAP-Java uses one per processor
   */
  public TrackedHomekitHttpServer(
      final InetAddress address, final int port, final int threads, final HomeKitSessions sessions) {
    this.address = address;
    this.port = port;
    this.threads = threads;
    this.sessions = sessions;
  }

  @Override
  public synchronized CompletableFuture<Integer> start(final HomekitClientConnectionFactory factory) {
    if (boss != null) {
      throw new IllegalStateException("the HomeKit server can only be started once");
    }
    boss = new NioEventLoopGroup(1);
    workers = new NioEventLoopGroup();
    blocking = new DefaultEventExecutorGroup(threads);
    final var bound = new CompletableFuture<Integer>();
    final var binding = new ServerBootstrap()
        .group(boss, workers)
        .channel(NioServerSocketChannel.class)
        .childHandler(new ChannelInitializer<SocketChannel>() {
          @Override
          protected void initChannel(final SocketChannel channel) {
            channel.pipeline()
                .addLast(HTTP_HANDLER, new HttpResponseEncoderAggregate())
                .addLast(new HttpRequestDecoder())
                .addLast(new HttpObjectAggregator(MAX_REQUEST_BYTES))
                .addLast(blocking, new RequestHandler(factory, sessions));
            channels.add(channel);
          }
        })
        .option(ChannelOption.SO_BACKLOG, 128)
        .childOption(ChannelOption.SO_KEEPALIVE, true)
        .bind(address, port);
    binding.addListener(_ -> {
      if (!binding.isSuccess()) {
        bound.completeExceptionally(binding.cause());
      } else if (binding.channel().localAddress() instanceof InetSocketAddress local) {
        bound.complete(local.getPort());
      } else {
        bound.completeExceptionally(
            new IllegalStateException("the HomeKit server did not bind to an IP address"));
      }
    });
    return bound;
  }

  @Override
  public synchronized void stop() {
    if (boss == null) {
      return;
    }
    channels.close().awaitUninterruptibly();
    workers.shutdownGracefully();
    boss.shutdownGracefully();
    blocking.shutdownGracefully();
  }

  /** HAP-Java calls this when the accessory list changes, so controllers reconnect and reload. */
  @Override
  public void resetConnections() {
    log.info("closing {} HomeKit connection(s) so controllers reload the accessories", channels.size());
    channels.close();
  }

  /**
   * One connection's requests, on a {@code blocking} thread: answering may wait on a
   * characteristic's value. Netty runs every callback of one channel on the same thread, so
   * the session needs no locking.
   */
  static final class RequestHandler extends SimpleChannelInboundHandler<FullHttpRequest> {

    private final HomekitClientConnectionFactory factory;
    private final HomeKitSessions sessions;
    private HomekitClientConnection connection;
    private HomeKitSessions.Session session;

    RequestHandler(final HomekitClientConnectionFactory factory, final HomeKitSessions sessions) {
      this.factory = factory;
      this.sessions = sessions;
    }

    @Override
    public void channelActive(final ChannelHandlerContext ctx) throws Exception {
      final Channel channel = ctx.channel();
      session = sessions.opened(String.valueOf(channel.remoteAddress()));
      connection = factory.createConnection(event -> {
        if (!channel.isActive()) {
          sessions.event(false);
          return;
        }
        sessions.event(true);
        channel.writeAndFlush(response(event));
      });
      super.channelActive(ctx);
    }

    @Override
    public void channelInactive(final ChannelHandlerContext ctx) throws Exception {
      if (connection != null) {
        connection.close();
      }
      if (session != null) {
        session.closed();
      }
      super.channelInactive(ctx);
    }

    @Override
    protected void channelRead0(final ChannelHandlerContext ctx, final FullHttpRequest request) {
      final var started = System.nanoTime();
      final var method = request.method().name();
      final var route = HomeKitSessions.Route.of(method, request.uri());
      try {
        final var response = connection.handleRequest(new Request(request));
        if (response.doUpgrade()) {
          // Pair-verify succeeded. This response goes out in the clear; everything after it
          // through the BinaryHandler, which encrypts and decrypts with the session keys.
          ctx.pipeline().addBefore(HTTP_HANDLER, "binary", new BinaryHandler(connection));
          session.verify();
        }
        session.request(route, HomeKitSessions.Outcome.ofStatus(response.getStatusCode()),
            System.nanoTime() - started);
        if (response.getStatusCode() >= 500) {
          log.atWarn()
              .addKeyValue("client.address", String.valueOf(ctx.channel().remoteAddress()))
              .addKeyValue("homekit.route", route.label())
              .addKeyValue("http.response.status_code", response.getStatusCode())
              .log("HomeKit {} request from {} answered {}",
                  route.label(), ctx.channel().remoteAddress(), response.getStatusCode());
        }
        ctx.writeAndFlush(response(response));
      } catch (Exception e) {
        session.request(route, HomeKitSessions.Outcome.FAILED, System.nanoTime() - started);
        log.atWarn()
            .setCause(e)
            .addKeyValue("client.address", String.valueOf(ctx.channel().remoteAddress()))
            .addKeyValue("homekit.route", route.label())
            .log("HomeKit {} request from {} failed", route.label(), ctx.channel().remoteAddress());
        final var body = Unpooled.copiedBuffer(
            ("Error: " + e.getMessage()).getBytes(StandardCharsets.UTF_8));
        final var error = new DefaultFullHttpResponse(
            HttpVersion.HTTP_1_1, HttpResponseStatus.INTERNAL_SERVER_ERROR, body);
        error.headers()
            .set(HttpHeaderNames.CONTENT_TYPE, "text/plain")
            .set(HttpHeaderNames.CONTENT_LENGTH, body.readableBytes())
            .set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
        ctx.writeAndFlush(error);
      }
    }

    @Override
    public void exceptionCaught(final ChannelHandlerContext ctx, final Throwable cause) {
      // A hub vanishing mid-read is an IOException and routine; anything else is a bug.
      if (cause instanceof IOException) {
        log.atDebug()
            .addKeyValue("client.address", String.valueOf(ctx.channel().remoteAddress()))
            .log("HomeKit connection from {} dropped: {}", ctx.channel().remoteAddress(), cause.toString());
      } else {
        log.atWarn()
            .setCause(cause)
            .addKeyValue("client.address", String.valueOf(ctx.channel().remoteAddress()))
            .log("HomeKit connection from {} failed; closing it", ctx.channel().remoteAddress());
      }
      ctx.close();
    }
  }

  /** HAP-Java's response, as Netty's: an EVENT/1.0 notification or an HTTP/1.1 reply. */
  static FullHttpResponse response(final HttpResponse homekit) {
    final var response = new DefaultFullHttpResponse(
        homekit.getVersion() == HttpResponse.HttpVersion.EVENT_1_0 ? EVENT_VERSION : HttpVersion.HTTP_1_1,
        HttpResponseStatus.valueOf(homekit.getStatusCode()),
        Unpooled.copiedBuffer(homekit.getBody()));
    homekit.getHeaders().forEach((name, value) -> response.headers().add(name, value));
    response.headers()
        .set(HttpHeaderNames.CONTENT_LENGTH, response.content().readableBytes())
        .set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
    return response;
  }

  /** Netty's request, as HAP-Java's. The body is copied once, up front. */
  private static final class Request implements HttpRequest {

    private final String uri;
    private final HttpMethod method;
    private final byte[] body;

    Request(final FullHttpRequest request) {
      uri = request.uri();
      method = switch (request.method().name()) {
        case "GET" -> HttpMethod.GET;
        case "POST" -> HttpMethod.POST;
        case "PUT" -> HttpMethod.PUT;
        default -> throw new IllegalArgumentException("unsupported HTTP method " + request.method());
      };
      body = new byte[request.content().readableBytes()];
      request.content().getBytes(request.content().readerIndex(), body);
    }

    @Override
    public String getUri() {
      return uri;
    }

    @Override
    public byte[] getBody() {
      return body;
    }

    @Override
    public HttpMethod getMethod() {
      return method;
    }
  }
}
