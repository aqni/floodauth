package io.github.aqni.floodauth.fixture;

import java.io.IOException;
import java.net.URI;
import java.util.function.UnaryOperator;
import net.lenni0451.commons.httpclient.HttpClient;
import net.lenni0451.commons.httpclient.HttpResponse;
import net.lenni0451.commons.httpclient.requests.HttpContentRequest;
import net.lenni0451.commons.httpclient.requests.HttpRequest;

/** Sends the SDK's method, headers and body to a local test endpoint. */
public final class LocalAuthenticationClient extends HttpClient {
  private final UnaryOperator<URI> route;

  public LocalAuthenticationClient(UnaryOperator<URI> route) {
    this.route = route;
  }

  @Override
  public HttpResponse execute(HttpRequest request) throws IOException {
    var url = route.apply(URI.create(request.getURL().toExternalForm())).toURL();
    var local = new HttpContentRequest(request.getMethod(), url);
    if (request instanceof HttpContentRequest post) local.setContent(post.getContent());
    request.forEachHeader(local::appendHeader);
    return super.execute(local);
  }
}
