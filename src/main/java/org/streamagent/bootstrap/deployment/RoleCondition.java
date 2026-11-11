package org.streamagent.bootstrap.deployment;

import org.springframework.context.annotation.*;
import org.springframework.core.type.AnnotatedTypeMetadata;

public class RoleCondition implements Condition {
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        String role = context.getEnvironment().getProperty("agent.deployment.role", "all");
        return role.equals("all")
                || role.equals(
                        metadata.getAnnotationAttributes(EnabledRole.class.getName()).get("value"));
    }
}
