package com.orchestrix.identity.security;

import com.orchestrix.identity.domain.WorkspaceRole;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Put on a WorkspaceContext controller parameter. The resolver reads the X-Workspace-Id header,
 * verifies the caller is an active member with at least {@link #role()}, and injects the context.
 */
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.RUNTIME)
public @interface CurrentWorkspace {

    WorkspaceRole role() default WorkspaceRole.MEMBER;
}
