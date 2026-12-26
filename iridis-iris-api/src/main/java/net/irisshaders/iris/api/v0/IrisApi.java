package net.irisshaders.iris.api.v0;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import dev.iridis.irisapi.IridisIrisApi;
import java.nio.ByteBuffer;
import java.util.function.IntFunction;

/**
 * Clean-room Apache-2.0 declaration of the published Iris API v0 interface so mods querying
 * shader state interoperate seamlessly with Iridis.
 */
public interface IrisApi {
    static IrisApi getInstance() {
        return IridisIrisApi.INSTANCE;
    }

    int getMinorApiRevision();

    boolean isShaderPackInUse();

    boolean isRenderingShadowPass();

    Object openMainIrisScreenObj(Object parent);

    String getMainScreenLanguageKey();

    IrisApiConfig getConfig();

    IrisTextVertexSink createTextVertexSink(int maxQuadCount, IntFunction<ByteBuffer> bufferProvider);

    float getSunPathRotation();

    void assignPipeline(RenderPipeline pipeline, IrisProgram program);

    void assignPipelineShadow(RenderPipeline pipeline, IrisShadowProgram program);

    void registerShadowRenderCallback(IrisShadowRenderCallback callback);

    boolean isReverseZDuringShaders();
}
