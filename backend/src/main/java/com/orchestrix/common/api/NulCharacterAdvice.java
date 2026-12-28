package com.orchestrix.common.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.reflect.Type;
import java.util.List;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.lang.NonNull;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

/**
 * Refuses a request body that contains a NUL character with 400, for every endpoint, before the controller
 * runs. Without it the database refuses the text later, which is a 500 and may come after a paid AI call.
 * It looks at the body as the controller will see it, so fields the API ignores are not checked.
 */
@ControllerAdvice
public class NulCharacterAdvice extends RequestBodyAdviceAdapter {

    private final ObjectMapper mapper;

    public NulCharacterAdvice(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public boolean supports(@NonNull MethodParameter parameter, @NonNull Type targetType,
                            @NonNull Class<? extends HttpMessageConverter<?>> converterType) {
        return true;
    }

    @Override
    @NonNull
    public Object afterBodyRead(@NonNull Object body, @NonNull HttpInputMessage input, @NonNull MethodParameter parameter,
                                @NonNull Type targetType, @NonNull Class<? extends HttpMessageConverter<?>> converterType) {
        NulCharacters.find(mapper.valueToTree(body)).ifPresent(path -> {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Invalid request", "Request validation failed",
                    List.of(path + ": must not contain the NUL character (U+0000)"));
        });
        return body;
    }
}
