package dev.iridis.irisapi;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.vertex.VertexFormat;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.IntFunction;
import net.irisshaders.iris.api.v0.IrisApi;
import net.irisshaders.iris.api.v0.IrisApiConfig;
import net.irisshaders.iris.api.v0.IrisProgram;
import net.irisshaders.iris.api.v0.IrisShadowProgram;
import net.irisshaders.iris.api.v0.IrisShadowRenderCallback;
import net.irisshaders.iris.api.v0.IrisTextVertexSink;

/**
 * Clean-room Apache-2.0 implementation of {@link IrisApi} backed by an attachable {@link Provider}
 * registered by {@code iridis-shaderpack}.
 */
public final class IridisIrisApi implements IrisApi {
    public static final IridisIrisApi INSTANCE = new IridisIrisApi();

    public interface Provider {
        boolean isShaderPackInUse();

        boolean isRenderingShadowPass();

        float getSunPathRotation();

        boolean isReverseZDuringShaders();

        boolean areShadersEnabled();

        void setShadersEnabledAndApply(boolean enabled);

        Object openShaderScreen(Object parent);
    }

    private volatile Provider provider;
    private final Map<RenderPipeline, IrisProgram> assignedPrograms = new ConcurrentHashMap<>();
    private final Map<RenderPipeline, IrisShadowProgram> assignedShadowPrograms = new ConcurrentHashMap<>();
    private final List<IrisShadowRenderCallback> shadowCallbacks = new CopyOnWriteArrayList<>();

    private final IrisApiConfig config = new IrisApiConfig() {
        @Override
        public boolean areShadersEnabled() {
            Provider p = provider;
            return p != null && p.areShadersEnabled();
        }

        @Override
        public void setShadersEnabledAndApply(boolean enabled) {
            Provider p = provider;
            if (p != null) {
                p.setShadersEnabledAndApply(enabled);
            }
        }
    };

    private IridisIrisApi() {}

    public void attachProvider(Provider provider) {
        this.provider = provider;
    }

    public IrisProgram assignedProgram(RenderPipeline pipeline) {
        return assignedPrograms.get(pipeline);
    }

    public IrisShadowProgram assignedShadowProgram(RenderPipeline pipeline) {
        return assignedShadowPrograms.get(pipeline);
    }

    public List<IrisShadowRenderCallback> shadowCallbacks() {
        return shadowCallbacks;
    }

    @Override
    public int getMinorApiRevision() {
        return 4;
    }

    @Override
    public boolean isShaderPackInUse() {
        Provider p = this.provider;
        return p != null && p.isShaderPackInUse();
    }

    @Override
    public boolean isRenderingShadowPass() {
        Provider p = this.provider;
        return p != null && p.isRenderingShadowPass();
    }

    @Override
    public Object openMainIrisScreenObj(Object parent) {
        Provider p = this.provider;
        return p != null ? p.openShaderScreen(parent) : parent;
    }

    @Override
    public String getMainScreenLanguageKey() {
        return "iridis.options.shaderPacks";
    }

    @Override
    public IrisApiConfig getConfig() {
        return this.config;
    }

    @Override
    public IrisTextVertexSink createTextVertexSink(int maxQuadCount, IntFunction<ByteBuffer> bufferProvider) {
        Objects.requireNonNull(bufferProvider, "bufferProvider");
        int bytesPerVertex = 28;
        ByteBuffer buffer = bufferProvider.apply(Math.max(1, maxQuadCount) * 4 * bytesPerVertex);
        return new IridisTextVertexSink(buffer);
    }

    @Override
    public float getSunPathRotation() {
        Provider p = this.provider;
        return p != null ? p.getSunPathRotation() : 0.0F;
    }

    @Override
    public void assignPipeline(RenderPipeline pipeline, IrisProgram program) {
        if (pipeline != null && program != null) {
            assignedPrograms.put(pipeline, program);
        }
    }

    @Override
    public void assignPipelineShadow(RenderPipeline pipeline, IrisShadowProgram program) {
        if (pipeline != null && program != null) {
            assignedShadowPrograms.put(pipeline, program);
        }
    }

    @Override
    public void registerShadowRenderCallback(IrisShadowRenderCallback callback) {
        if (callback != null) {
            shadowCallbacks.add(callback);
        }
    }

    @Override
    public boolean isReverseZDuringShaders() {
        Provider p = this.provider;
        return p != null && p.isReverseZDuringShaders();
    }

    private static final class IridisTextVertexSink implements IrisTextVertexSink {
        private final ByteBuffer buffer;

        IridisTextVertexSink(ByteBuffer buffer) {
            this.buffer = buffer;
        }

        @Override
        public VertexFormat getUnderlyingVertexFormat() {
            return null;
        }

        @Override
        public ByteBuffer getUnderlyingByteBuffer() {
            return this.buffer;
        }

        @Override
        public void quad(
            float x1,
            float y1,
            float x2,
            float y2,
            float z,
            int color,
            float u1,
            float v1,
            float u2,
            float v2,
            int light
        ) {
            putVertex(x1, y1, z, color, u1, v1, light);
            putVertex(x1, y2, z, color, u1, v2, light);
            putVertex(x2, y2, z, color, u2, v2, light);
            putVertex(x2, y1, z, color, u2, v1, light);
        }

        private void putVertex(float x, float y, float z, int color, float u, float v, int light) {
            buffer.putFloat(x);
            buffer.putFloat(y);
            buffer.putFloat(z);
            buffer.putInt(color);
            buffer.putFloat(u);
            buffer.putFloat(v);
            buffer.putInt(light);
        }
    }
}
