package dev.adityaraj.steadyflow.webhook.config;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.Arrays;
import java.util.Map;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;

/** Creates the annotated bean only when {@code steadyflow.roles} includes the given role (ADR 0003). */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@Conditional(ConditionalOnRole.OnRoleCondition.class)
public @interface ConditionalOnRole {

    Role value();

    class OnRoleCondition implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            Map<String, Object> attributes = metadata.getAnnotationAttributes(ConditionalOnRole.class.getName());
            Role wanted = (Role) attributes.get("value");
            String roles = context.getEnvironment().getProperty("steadyflow.roles", "");
            return Arrays.stream(roles.split(","))
                    .map(String::trim)
                    .anyMatch(role -> role.equalsIgnoreCase(wanted.name()));
        }
    }
}
