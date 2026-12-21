package com.orchestrix.identity.security;

import com.orchestrix.common.api.ApiException;
import com.orchestrix.identity.WorkspaceAccessService;
import com.orchestrix.identity.WorkspaceContext;
import org.springframework.core.MethodParameter;
import org.springframework.lang.NonNull;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

@Component
public class WorkspaceContextResolver implements HandlerMethodArgumentResolver {

    public static final String WORKSPACE_HEADER = "X-Workspace-Id";

    private final WorkspaceAccessService access;

    public WorkspaceContextResolver(WorkspaceAccessService access) {
        this.access = access;
    }

    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return parameter.hasParameterAnnotation(CurrentWorkspace.class)
                && parameter.getParameterType().equals(WorkspaceContext.class);
    }

    @Override
    public Object resolveArgument(@NonNull MethodParameter parameter, ModelAndViewContainer mavContainer,
                                  @NonNull NativeWebRequest webRequest, WebDataBinderFactory binderFactory) {
        CurrentWorkspace annotation = parameter.getParameterAnnotation(CurrentWorkspace.class);
        String header = webRequest.getHeader(WORKSPACE_HEADER);
        Long workspaceId;
        try {
            workspaceId = header == null ? null : Long.valueOf(header.trim());
        } catch (NumberFormatException e) {
            throw ApiException.badRequest(WORKSPACE_HEADER + " must be a number");
        }
        return access.require(currentUserId(), workspaceId, annotation.role());
    }

    public static Long currentUserId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof Jwt jwt)) {
            throw new ApiException(org.springframework.http.HttpStatus.UNAUTHORIZED, "Unauthorized", "Not authenticated");
        }
        return Long.valueOf(jwt.getSubject());
    }
}
