package org.shp.web.errors;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.http.converter.HttpMessageNotWritableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * Convert every error into the standard format. Unknown error → 500 {@code internal-error} and do
 * NOT expose the exception content (which may contain PII).
 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ShpExceptionHandler {
  private static final Logger LOG = LoggerFactory.getLogger(ShpExceptionHandler.class);

  @ExceptionHandler(ShpException.class)
  void shp(ShpException ex, HttpServletRequest req, HttpServletResponse res) throws IOException {
    ErrorWriter.write(req, res, ex.info(), ex.detail(), ex.retryAfter());
  }

  @ExceptionHandler({
    HttpMessageNotReadableException.class,
    MethodArgumentTypeMismatchException.class,
    MissingServletRequestParameterException.class,
    MissingRequestHeaderException.class
  })
  void badRequest(Exception ex, HttpServletRequest req, HttpServletResponse res)
      throws IOException {
    ErrorWriter.write(req, res, ErrorCatalog.get("validation-failed"), null, null);
  }

  @ExceptionHandler(NoResourceFoundException.class)
  void notFound(HttpServletRequest req, HttpServletResponse res) throws IOException {
    ErrorWriter.write(req, res, ErrorCatalog.get("not-found"), null, null);
  }

  @ExceptionHandler({
    HttpRequestMethodNotSupportedException.class,
    HttpMediaTypeNotSupportedException.class
  })
  void unsupported(HttpServletRequest req, HttpServletResponse res) throws IOException {
    ErrorWriter.write(req, res, ErrorCatalog.get("validation-failed"), null, null);
  }

  /**
   * The client closed its connection: not a server fault. The unused response parameter tells
   * Spring that the request is handled, so nothing is written to the closed response.
   */
  @ExceptionHandler(AsyncRequestNotUsableException.class)
  void disconnected(HttpServletResponse res) {
    LOG.debug("Client disconnected; the response was not fully sent");
  }

  @ExceptionHandler(Exception.class)
  void unexpected(Exception ex, HttpServletRequest req, HttpServletResponse res)
      throws IOException {
    if (ex instanceof HttpMessageNotWritableException && causedByDisconnect(ex)) {
      disconnected(res);
      return;
    }
    LOG.error("Unhandled exception", ex);
    ErrorWriter.write(req, res, ErrorCatalog.get("internal-error"), null, null);
  }

  /** A failed body write arrives wrapped in the converter's exception. */
  private static boolean causedByDisconnect(Exception ex) {
    Throwable cause = ex.getCause();
    // Bounded, because a cause chain can be cyclic.
    for (int depth = 0; cause != null && depth < 10; depth++, cause = cause.getCause()) {
      if (cause instanceof AsyncRequestNotUsableException) {
        return true;
      }
    }
    return false;
  }
}
