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
 * Un corps de requête qui n'est pas du JSON valide → <strong>400 {@code MALFORMED_BODY}</strong>,
 * pour toute l'API, au lieu du 500 anonyme des gestionnaires de modules (mesuré le 2026-10-02 :
 * {@code PATCH /devices/{id}} au JSON cassé → 500 {@code UNKNOWN}).
 *
 * <p>Ordre <strong>-4</strong>, devant {@code FeatureDisabledWebExceptionHandler} (-3) et les
 * gestionnaires des modules (-2). Ne rend JAMAIS le corps reçu ni le message de Jackson (qui en
 * recopie un extrait) : un code, un message fixe.</p>
 *
 * <p><strong>Seules les erreurs de LECTURE DU CORPS</strong> sont des fautes du client. Une erreur
 * de lecture Jackson survenue ailleurs — une ligne illisible en base, relue par
 * {@code JsonUtils.parseJson} — reste un 500 : c'est le serveur qui est en faute. Le critère : une
 * {@link DecodingException} de Spring, ou une erreur de lecture Jackson levée depuis les codecs HTTP
 * ({@code org.springframework.http.codec}) ou depuis {@code JsonUtils.toJsonPatch} (document JSON
 * Patch de la requête).</p>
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
            log.info("400 {} sur {} {} ({})", CODE, request.method(), request.path(), error.getClass().getSimpleName());
            Error body = new Error();
            body.setCode(CODE);
            body.setMessage("Request body is not valid JSON");
            return ServerResponse.status(HttpStatus.BAD_REQUEST).contentType(DATA_ERROR).bodyValue(body);
        }
        // Pas pour nous : au gestionnaire suivant.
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
        // Jackson 2 (json-patch) : nommé par chaîne, JsonUtils reste le seul fichier à importer Jackson 2.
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
