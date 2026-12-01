package com.bloxbean.cardano.yaci.store.blockfrost.common.timeout;

import com.bloxbean.cardano.yaci.store.blockfrost.common.exception.BFDataAccessExceptionHandler;
import com.bloxbean.cardano.yaci.store.blockfrost.common.exception.BFErrorResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.AbstractJackson2HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

/**
 * Turns the response of a Blockfrost request into a 504 when one of its queries timed out, even if the code
 * that ran the query caught the exception and went on to build an empty or partial result.
 * <p>
 * Likewise, the response is turned into a 500 when one of the request's statements failed for another reason (lock
 * exhaustion, lost connection, ...), unless it already is a server error.
 */
@Slf4j
@ControllerAdvice(basePackages = BFQueryTimeoutInterceptor.BLOCKFROST_PACKAGE)
public class BFTimeoutResponseAdvice implements ResponseBodyAdvice<Object> {

    public static final String MESSAGE = "The query took too long to complete.";

    @Override
    public boolean supports(MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
        return true;
    }

    @Override
    public Object beforeBodyWrite(Object body, MethodParameter returnType, MediaType selectedContentType,
                                  Class<? extends HttpMessageConverter<?>> selectedConverterType,
                                  ServerHttpRequest request, ServerHttpResponse response) {
        if (!BFQueryTimeoutContext.isTimedOut())
            return BFQueryTimeoutContext.isFailed() ? failedResponse(body, selectedConverterType, request, response)
                    : body;

        HttpStatus status = HttpStatus.GATEWAY_TIMEOUT;
        response.setStatusCode(status);
        if (body instanceof BFErrorResponse error && error.getStatusCode() == status.value())
            return body;

        log.warn("Blockfrost request {} hit the query timeout; replacing its response with {}",
                request.getURI().getPath(), status.value());

        if (!AbstractJackson2HttpMessageConverter.class.isAssignableFrom(selectedConverterType))
            return body instanceof String ? MESSAGE : null;

        return timeoutResponse();
    }

    private Object failedResponse(Object body, Class<? extends HttpMessageConverter<?>> selectedConverterType,
                                  ServerHttpRequest request, ServerHttpResponse response) {
        if (body instanceof BFErrorResponse error && error.getStatusCode() >= 500)
            return body;

        HttpStatus status = HttpStatus.INTERNAL_SERVER_ERROR;
        response.setStatusCode(status);
        log.warn("A database statement of Blockfrost request {} failed and its error was not propagated; " +
                "replacing its response with {}", request.getURI().getPath(), status.value());

        if (!AbstractJackson2HttpMessageConverter.class.isAssignableFrom(selectedConverterType))
            return body instanceof String ? BFDataAccessExceptionHandler.MESSAGE : null;

        return BFDataAccessExceptionHandler.databaseErrorResponse();
    }

    public static BFErrorResponse timeoutResponse() {
        HttpStatus status = HttpStatus.GATEWAY_TIMEOUT;
        return new BFErrorResponse(status.getReasonPhrase(), MESSAGE, status.value());
    }
}
