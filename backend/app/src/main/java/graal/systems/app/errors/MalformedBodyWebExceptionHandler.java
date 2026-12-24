// SPDX-License-Identifier: Apache-2.0
package graal.systems.app.errors;

import graal.systems.core.Error;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.web.WebProperties;
import org.springframework.boot.webflux.autoconfigure.error.AbstractErrorWebExceptionHandler;
import org.springframework.boot.webflux.error.ErrorAttributes;
import org.springframework.context.ApplicationContext;
import org.springframework.core.annotation.Order;
import org.springframework.core.codec.DecodingException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RequestPredicates;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import tools.jackson.core.exc.StreamReadException;
import tools.jackson.databind.exc.MismatchedInputException;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * A request body that is not valid JSON → <strong>400 {@code MALFORMED_BODY}</strong>,
 * for the whole API, instead of the anonymous 500 of the module handlers (measured on 2026-10-02:
 * {@code PATCH /devices/{id}} with broken JSON → 500 {@code UNKNOWN}).
 *
 * <p>Order <strong>-4</strong>, ahead of {@code FeatureDisabledWebExceptionHandler} (-3) and the
 * module handlers (-2). NEVER returns the received body nor Jackson's message (which
 * copies an excerpt of it): a code, a fixed message.</p>
 *
 * <p><strong>Only BODY READING errors</strong> are the client's fault. A Jackson read
 * error occurring elsewhere — an unreadable row in the database, re-read by
 * {@code JsonUtils.parseJson} — stays a 500: it is the server that is at fault. The criterion: a
 * Spring {@link DecodingException}, or a Jackson read error thrown from the HTTP codecs
 * ({@code org.springframework.http.codec}) or from {@code JsonUtils.toJsonPatch} (JSON
 * Patch document of the request).</p>
 */
@Slf4j
@Component
@Order(-4)
public class MalformedBodyWebExceptionHandler extends AbstractErrorWebExceptionHandler {

    public static final String CODE = "MALFORMED_BODY";

    static final MediaType DATA_ERROR = MediaType.parseMediaType("application/vnd.graal.systems.v1.error+json;charset=UTF-8");

    public MalformedBodyWebExceptionHandler(ErrorAttributes errorAttributes,
                                            WebProperties webProperties,
                                            ApplicationContext applicationContext,
                                            ServerCodecConfigurer serverCodecConfigurer) {
        super(errorAttributes, webProperties.getResources(), applicationContext);
        super.setMessageWriters(serverCodecConfigurer.getWriters());
        super.setMessageReaders(serverCodecConfigurer.getReaders());
    }

    @Override
    protected RouterFunction<ServerResponse> getRoutingFunction(ErrorAttributes errorAttributes) {
        return RouterFunctions.route(RequestPredicates.all(), this::render);
    }

    private Mono<ServerResponse> render(ServerRequest request) {
        Throwable error = getError(request);
        if (isMalformedBody(error)) {
            log.info("400 {} on {} {} ({})", CODE, request.method(), request.path(), error.getClass().getSimpleName());
            Error body = new Error();
            body.setCode(CODE);
            body.setMessage("Request body is not valid JSON");
            return ServerResponse.status(HttpStatus.BAD_REQUEST).contentType(DATA_ERROR).bodyValue(body);
        }
        // Not for us: to the next handler.
        return Mono.error(error);
    }

    static boolean isMalformedBody(Throwable error) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable t = error; t != null && seen.add(t); t = t.getCause()) {
            if (t instanceof DecodingException) {
                return true;
            }
            if (isJacksonReadError(t) && thrownWhileReadingTheRequest(t)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isJacksonReadError(Throwable t) {
        if (t instanceof StreamReadException || t instanceof MismatchedInputException) {
            return true;
        }
        // Jackson 2 (json-patch): named by string, JsonUtils remains the only file to import Jackson 2.
        String name = t.getClass().getName();
        return name.equals("com.fasterxml.jackson.core.JsonParseException")
                || name.startsWith("com.fasterxml.jackson.databind.exc.") && name.endsWith("Exception")
                && !name.endsWith("InvalidDefinitionException");
    }

    private static boolean thrownWhileReadingTheRequest(Throwable t) {
        for (StackTraceElement frame : t.getStackTrace()) {
            String className = frame.getClassName();
            if (className.startsWith("org.springframework.http.codec.")
                    || className.equals("graal.systems.rest.JsonUtils") && frame.getMethodName().equals("toJsonPatch")) {
                return true;
            }
        }
        return false;
    }
}
