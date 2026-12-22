package com.orchestrix.tool.email;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;

/**
 * Creates a bean only when real email is switched on, and never in the public demo. The profile
 * check is separate on purpose: the demo's logins are public, so even setting
 * ORCHESTRIX_EMAIL_ENABLED on that host must not let visitors send email.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Profile("!demo")
@ConditionalOnProperty("orchestrix.email.enabled")
@interface EmailEnabled {
}
