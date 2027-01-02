#version 330
#extension GL_ARB_separate_shader_objects : require

// 文件职责：计算 MMD 实体主通道、Toon、描边与发光片元颜色。
// MC 26.2 规范：uniform 全部改为 std140 uniform block，include 语法为 #moj_import <minecraft:xxx.glsl>.

#moj_import <minecraft:fog.glsl>

uniform sampler2D Sampler0;

// MMD 自有 uniform 块：成员顺序必须与 MmdGpuDrawDevice 的 Std140Builder 写入顺序逐项一致，
// std140 自然对齐后各成员偏移为 0/64/128/144/160/164/168/172/176/180/184/188/192/196/200/208/224/240，块大小 256 字节。
layout(std140) uniform MmdUniforms {
    mat4 MmdModelMat;
    mat4 MmdViewMat;
    vec4 MmdMaterialColor;
    vec4 MmdColorModulator;
    float MmdAlpha;
    float MmdLightFactor;
    float MmdOutlineWidth;
    float MmdEmission;
    int MmdToonLevels;
    float MmdRimPower;
    float MmdRimIntensity;
    float MmdSpecularPower;
    float MmdSpecularIntensity;
    float MmdFogFactor;
    float MmdMinAlpha;
    vec3 MmdOutlineColor;
    vec3 MmdToonShadowColor;
    vec4 MmdToonLightDir; // xyz=世界太阳/月亮方向（已钳制 Y）；w: 0=经典, 1..2=二次元普通+sunStrength, 3..4=二次元脸部+sunStrength
};

layout(location = 0) in float sphericalVertexDistance;
layout(location = 1) in float cylindricalVertexDistance;
layout(location = 2) in vec4 vertexColor;
layout(location = 3) in vec2 texCoord0;
layout(location = 4) in vec3 viewNormal;
layout(location = 5) in vec3 viewPosition;
layout(location = 6) in vec3 viewLightDirection;
layout(location = 7) in float outlineFade;

layout(location = 0) out vec4 fragColor;

vec3 safeNormalize(vec3 v, vec3 fallback) {
    float lenSq = dot(v, v);
    return lenSq > 1e-12 ? v * inversesqrt(lenSq) : fallback;
}

void main() {
    bool isAnime = MmdToonLightDir.w >= 0.5;
    bool isFace = MmdToonLightDir.w >= 2.5;
    float sunStrength = isFace
        ? clamp(MmdToonLightDir.w - 3.0, 0.0, 1.0)
        : (isAnime ? clamp(MmdToonLightDir.w - 1.0, 0.0, 1.0) : 1.0);
#ifdef MMD_OUTLINE
    vec4 texel = texture(Sampler0, texCoord0);
    float luminance = dot(texel.rgb, vec3(0.299, 0.587, 0.114));
    vec3 outlineRgb;
    if (isAnime) {
        // 贴图同色系加深描边：皮肤偏暖棕、红发偏暗红、白发偏浅灰蓝。
        vec3 tinted = texel.rgb * texel.rgb * 0.45;
        outlineRgb = mix(tinted, MmdOutlineColor, 0.28);
    } else {
        outlineRgb = MmdOutlineColor * mix(1.0, luminance, 0.4);
    }
    outlineRgb *= mix(max(MmdLightFactor, 0.18), 1.0, MmdEmission);
    vec4 color = vec4(outlineRgb, texel.a * MmdAlpha * outlineFade);
#else
    vec4 color = texture(Sampler0, texCoord0) * vertexColor * MmdColorModulator;
    color.rgb *= MmdMaterialColor.rgb;
    color.rgb *= mix(MmdLightFactor, 1.0, MmdEmission);
    color.a *= MmdAlpha;
#ifdef MMD_TOON
    vec3 normal = safeNormalize(viewNormal, vec3(0.0, 1.0, 0.0));
    vec3 viewDirection = safeNormalize(-viewPosition, vec3(0.0, 0.0, 1.0));
    vec3 lightDirection = safeNormalize(viewLightDirection, vec3(0.0, 1.0, 0.0));
    float halfLambert = clamp(dot(normal, lightDirection) * 0.5 + 0.5, 0.0, 1.0);
    vec3 albedo = color.rgb;
    if (isAnime) {
        // 2 阶干净赛璐珞：压实暗部冷暖色相偏移 + 乘法染色交界过渡 + 随 sunStrength 收轻夜间/室内对比
        float shadowBand = isFace
            ? smoothstep(0.43, 0.57, halfLambert)
            : smoothstep(0.47, 0.53, halfLambert);
        float luma = dot(albedo, vec3(0.299, 0.587, 0.114));
        vec3 satAlbedo = clamp(mix(vec3(luma), albedo, 1.16), 0.0, 1.0);
        float warmth = clamp((albedo.r - albedo.b) * 2.0 + 0.5, 0.0, 1.0);
        vec3 warmShift = vec3(0.82, 0.70, 0.66);
        vec3 coolShift = vec3(0.68, 0.72, 0.84);
        vec3 shadowTint = mix(coolShift, warmShift, warmth)
            * mix(vec3(1.0), MmdToonShadowColor, 0.25);
        // 脸部与身体共用同一套暗部色相，只轻轻提亮 14%，避免背光时出现“白脸贴在暗身体上”的断层
        vec3 shadowFloor = isFace
            ? mix(shadowTint, vec3(1.0), 0.14)
            : shadowTint;
        // 晒不到太阳（室内/矿洞/深夜）时 sunStrength 归 0，彻底消除太阳方向分界线
        vec3 effectiveShadow = mix(vec3(1.0), shadowFloor, sunStrength);
        vec3 shadedAlbedo = mix(albedo, satAlbedo, sunStrength);
        vec3 shaded = mix(shadedAlbedo * effectiveShadow, albedo, shadowBand);

        // 明暗交界带改乘法暖润染色，杜绝浅色皮肤和白衣过曝发白
        float tDelta = (halfLambert - 0.50) / 0.065;
        float terminator = exp(-tDelta * tDelta);
        shaded *= mix(vec3(1.0), vec3(1.0, 0.84, 0.78),
            terminator * (isFace ? 0.26 : 0.35) * sunStrength);

        // 边缘光直接按滑块强度走（归 0 可关），并随白天露天程度衰减
        float rimMask = smoothstep(0.35, 0.75, halfLambert);
        float rimBase = clamp(1.0 - max(dot(normal, viewDirection), 0.0), 0.0, 1.0);
        float rim = (rimBase > 0.0 ? pow(rimBase, max(MmdRimPower, 1.5)) : 0.0)
            * MmdRimIntensity * rimMask * sunStrength;
        if (isFace) {
            rim *= 0.35;
        }

        // 高光去除硬切与保底，避免无遮罩时在大腿皮肤和布料上拉出油腻大白条
        vec3 specColor = vec3(0.0);
        if (!isFace && MmdSpecularIntensity > 1e-4) {
            vec3 halfDirection = safeNormalize(lightDirection + viewDirection, viewDirection);
            float specBase = max(dot(normal, halfDirection), 0.0);
            float specularRaw = specBase > 0.0 ? pow(specBase, max(MmdSpecularPower, 1e-4)) : 0.0;
            float specSoft = specularRaw * MmdSpecularIntensity
                * smoothstep(0.48, 0.72, halfLambert) * sunStrength;
            specColor = mix(vec3(1.0), albedo, 0.35) * specSoft;
        }
        color.rgb = shaded + albedo * rim + specColor;
    } else {
        float levels = max(float(MmdToonLevels), 2.0);
        float scaledBand = halfLambert * (levels - 1.0);
        float bandBase = floor(scaledBand);
        float lightBand = (bandBase + smoothstep(0.42, 0.58, fract(scaledBand))) / (levels - 1.0);
        vec3 coldShadow = mix(MmdToonShadowColor, vec3(0.55, 0.65, 0.85), 0.2);
        color.rgb = albedo * mix(coldShadow, vec3(1.0), lightBand);

        float shadowMask = 1.0 - smoothstep(0.45, 0.7, halfLambert);
        float rimBase = clamp(1.0 - max(dot(normal, viewDirection), 0.0), 0.0, 1.0);
        float rim = (rimBase > 0.0 ? pow(rimBase, max(MmdRimPower, 1e-4)) : 0.0)
            * MmdRimIntensity * shadowMask;
        vec3 halfDirection = safeNormalize(lightDirection + viewDirection, viewDirection);
        float specBase = max(dot(normal, halfDirection), 0.0);
        float specularRaw = specBase > 0.0 ? pow(specBase, max(MmdSpecularPower, 1e-4)) : 0.0;
        float specular = smoothstep(0.45, 0.55, specularRaw) * MmdSpecularIntensity
            * smoothstep(0.45, 0.7, halfLambert);
        color.rgb += albedo * rim + vec3(specular);
    }
#endif
#ifdef MMD_EMISSIVE
    color.rgb = max(color.rgb, texture(Sampler0, texCoord0).rgb * MmdMaterialColor.rgb);
#endif
#endif
    if (color.a <= 0.1) {
        discard;
    }
    color.a = max(color.a, MmdMinAlpha);
    vec4 fogged = apply_fog(color, sphericalVertexDistance, cylindricalVertexDistance,
        FogEnvironmentalStart, FogEnvironmentalEnd,
        FogRenderDistanceStart, FogRenderDistanceEnd, FogColor);
    fragColor = vec4(mix(color.rgb, fogged.rgb, MmdFogFactor), color.a);
}
