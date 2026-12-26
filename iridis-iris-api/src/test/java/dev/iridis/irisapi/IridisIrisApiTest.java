package dev.iridis.irisapi;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import net.irisshaders.iris.api.v0.IrisApi;
import org.junit.jupiter.api.Test;

class IridisIrisApiTest {
    @Test
    void providerWiringAndTextSinkWork() {
        AtomicBoolean enabled = new AtomicBoolean(true);
        IridisIrisApi.INSTANCE.attachProvider(new IridisIrisApi.Provider() {
            @Override public boolean isShaderPackInUse() { return enabled.get(); }
            @Override public boolean isRenderingShadowPass() { return false; }
            @Override public float getSunPathRotation() { return -35.0f; }
            @Override public boolean isReverseZDuringShaders() { return false; }
            @Override public boolean areShadersEnabled() { return enabled.get(); }
            @Override public void setShadersEnabledAndApply(boolean v) { enabled.set(v); }
            @Override public Object openShaderScreen(Object parent) { return parent; }
        });

        IrisApi api = IrisApi.getInstance();
        assertTrue(api.getMinorApiRevision() >= 4);
        assertTrue(api.isShaderPackInUse());
        assertEquals(-35.0f, api.getSunPathRotation(), 0.001f);

        api.getConfig().setShadersEnabledAndApply(false);
        assertFalse(api.isShaderPackInUse());

        var sink = api.createTextVertexSink(4, ByteBuffer::allocateDirect);
        sink.quad(0f, 0f, 10f, 10f, 0f, 0xFFFFFFFF, 0f, 0f, 1f, 1f, 0x00F000F0);
        assertEquals(4 * 28, sink.getUnderlyingByteBuffer().position());
    }
}
