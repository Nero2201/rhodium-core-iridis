package dev.rhodium.backend;

/**
 * Native GPU resource whose release must wait until in-flight command buffers finish using it.
 */
@FunctionalInterface
public interface MetalDestroyable {
    void destroyNow();
}
