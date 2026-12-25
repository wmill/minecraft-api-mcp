package ca.waltermiller.mcpapi.endpoints;

/** A write's result and what it changed; {@code edit} is null when nothing changed or {@code reason} says it wasn't captured. */
record Edited<T extends OperationResult>(T result, BlockEdit edit, String reason) implements OperationResult {
    public boolean success() { return result.success(); }
    public String error() { return result.error(); }
    public int failureStatus() { return result.failureStatus(); }
}
