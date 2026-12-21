package com.orchestrix.identity.security;

import java.util.List;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class WebConfig implements WebMvcConfigurer {

    private final WorkspaceContextResolver workspaceContextResolver;

    public WebConfig(WorkspaceContextResolver workspaceContextResolver) {
        this.workspaceContextResolver = workspaceContextResolver;
    }

    @Override
    public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
        resolvers.add(workspaceContextResolver);
    }
}
