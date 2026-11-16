package dev.adityaraj.steadyflow.engine.api;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

/** All workflow types known to this process, registered at startup. Immutable once built. */
public final class WorkflowRegistry {

    private final Map<String, WorkflowDefinition> byType;

    public WorkflowRegistry(Collection<WorkflowDefinition> definitions) {
        Map<String, WorkflowDefinition> map = new HashMap<>();
        for (WorkflowDefinition definition : definitions) {
            if (map.putIfAbsent(definition.type(), definition) != null) {
                throw new IllegalArgumentException("workflow type '" + definition.type() + "' is registered twice");
            }
        }
        this.byType = Map.copyOf(map);
    }

    /** @throws UnknownWorkflowException if the type is not registered in this process */
    public WorkflowDefinition get(String type) {
        WorkflowDefinition definition = byType.get(type);
        if (definition == null) {
            throw new UnknownWorkflowException(type);
        }
        return definition;
    }

    public static final class UnknownWorkflowException extends RuntimeException {
        UnknownWorkflowException(String type) {
            super("no workflow registered for type '" + type + "'");
        }
    }
}
