#include "tiling_blender.h"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <limits>
#include <new>

namespace upscaler4k {

namespace {

inline float clampFloat(float v, float lo, float hi) {
    return std::max(lo, std::min(hi, v));
}

inline uint8_t toByte(float v) {
    const float clamped = clampFloat(v, 0.0f, 255.0f);
    return static_cast<uint8_t>(std::lround(clamped));
}

inline float computeAxisFeatherWeight(
    int pos,
    int keepStart,
    int keepEnd,
    int fadeStartEnd,
    int fadeEndStart,
    bool hasPrevNeighbor,
    bool hasNextNeighbor
) {
    float weight = 1.0f;
    if (hasPrevNeighbor && pos < fadeStartEnd) {
        const int span = std::max(1, fadeStartEnd - keepStart);
        const float t = (static_cast<float>(pos - keepStart) + 0.5f) / static_cast<float>(span);
        weight = std::min(weight, clampFloat(t, 0.0f, 1.0f));
    }
    if (hasNextNeighbor && pos >= fadeEndStart) {
        const int span = std::max(1, keepEnd - fadeEndStart);
        const float t = (static_cast<float>(keepEnd - pos) - 0.5f) / static_cast<float>(span);
        weight = std::min(weight, clampFloat(t, 0.0f, 1.0f));
    }
    return weight;
}

inline void sampleRgbBilinear(
    const float* tileRgb,
    int tileW,
    int tileH,
    double sx,
    double sy,
    float& outR,
    float& outG,
    float& outB
) {
    const double cx = std::clamp(sx, 0.0, static_cast<double>(tileW - 1));
    const double cy = std::clamp(sy, 0.0, static_cast<double>(tileH - 1));

    const int x0 = static_cast<int>(std::floor(cx));
    const int y0 = static_cast<int>(std::floor(cy));
    const int x1 = std::min(x0 + 1, tileW - 1);
    const int y1 = std::min(y0 + 1, tileH - 1);

    const float fx = static_cast<float>(cx - x0);
    const float fy = static_cast<float>(cy - y0);
    const float wx0 = 1.0f - fx;
    const float wy0 = 1.0f - fy;

    const float* p00 = tileRgb + (static_cast<size_t>(y0) * tileW + x0) * 3;
    const float* p10 = tileRgb + (static_cast<size_t>(y0) * tileW + x1) * 3;
    const float* p01 = tileRgb + (static_cast<size_t>(y1) * tileW + x0) * 3;
    const float* p11 = tileRgb + (static_cast<size_t>(y1) * tileW + x1) * 3;

    const float w00 = wx0 * wy0;
    const float w10 = fx * wy0;
    const float w01 = wx0 * fy;
    const float w11 = fx * fy;

    outR = p00[0] * w00 + p10[0] * w10 + p01[0] * w01 + p11[0] * w11;
    outG = p00[1] * w00 + p10[1] * w10 + p01[1] * w01 + p11[1] * w11;
    outB = p00[2] * w00 + p10[2] * w10 + p01[2] * w01 + p11[2] * w11;
}

inline void sampleRgbAreaBox(
    const float* tileRgb,
    int tileW,
    int tileH,
    double sx0,
    double sy0,
    double sx1,
    double sy1,
    float& outR,
    float& outG,
    float& outB
) {
    const double left = std::clamp(sx0, 0.0, static_cast<double>(tileW));
    const double right = std::clamp(sx1, left, static_cast<double>(tileW));
    const double top = std::clamp(sy0, 0.0, static_cast<double>(tileH));
    const double bottom = std::clamp(sy1, top, static_cast<double>(tileH));

    if (right - left <= 1e-6 || bottom - top <= 1e-6) {
        sampleRgbBilinear(tileRgb, tileW, tileH, (left + right) * 0.5 - 0.5, (top + bottom) * 0.5 - 0.5, outR, outG, outB);
        return;
    }

    const int ix0 = std::clamp(static_cast<int>(std::floor(left)), 0, tileW - 1);
    const int ix1 = std::clamp(static_cast<int>(std::ceil(right)), ix0 + 1, tileW);
    const int iy0 = std::clamp(static_cast<int>(std::floor(top)), 0, tileH - 1);
    const int iy1 = std::clamp(static_cast<int>(std::ceil(bottom)), iy0 + 1, tileH);

    double sumR = 0.0;
    double sumG = 0.0;
    double sumB = 0.0;
    double sumW = 0.0;

    for (int y = iy0; y < iy1; ++y) {
        const double oy = std::min(bottom, static_cast<double>(y + 1)) - std::max(top, static_cast<double>(y));
        if (oy <= 0.0) continue;
        const float* row = tileRgb + static_cast<size_t>(y) * tileW * 3;
        for (int x = ix0; x < ix1; ++x) {
            const double ox = std::min(right, static_cast<double>(x + 1)) - std::max(left, static_cast<double>(x));
            if (ox <= 0.0) continue;
            const double w = ox * oy;
            const float* p = row + x * 3;
            sumR += p[0] * w;
            sumG += p[1] * w;
            sumB += p[2] * w;
            sumW += w;
        }
    }

    if (sumW > 1e-9) {
        const double invW = 1.0 / sumW;
        outR = static_cast<float>(sumR * invW);
        outG = static_cast<float>(sumG * invW);
        outB = static_cast<float>(sumB * invW);
    } else {
        sampleRgbBilinear(tileRgb, tileW, tileH, (left + right) * 0.5 - 0.5, (top + bottom) * 0.5 - 0.5, outR, outG, outB);
    }
}

inline void sampleSourceRgbaBilinear(
    const uint8_t* srcRgba,
    int srcW,
    int srcH,
    size_t srcStrideBytes,
    double sx,
    double sy,
    float& outR,
    float& outG,
    float& outB,
    float& outA
) {
    const double cx = std::clamp(sx, 0.0, static_cast<double>(srcW - 1));
    const double cy = std::clamp(sy, 0.0, static_cast<double>(srcH - 1));

    const int x0 = static_cast<int>(std::floor(cx));
    const int y0 = static_cast<int>(std::floor(cy));
    const int x1 = std::min(x0 + 1, srcW - 1);
    const int y1 = std::min(y0 + 1, srcH - 1);

    const float fx = static_cast<float>(cx - x0);
    const float fy = static_cast<float>(cy - y0);
    const float wx0 = 1.0f - fx;
    const float wy0 = 1.0f - fy;

    const uint8_t* row0 = srcRgba + static_cast<size_t>(y0) * srcStrideBytes;
    const uint8_t* row1 = srcRgba + static_cast<size_t>(y1) * srcStrideBytes;

    const uint8_t* p00 = row0 + static_cast<size_t>(x0) * 4;
    const uint8_t* p10 = row0 + static_cast<size_t>(x1) * 4;
    const uint8_t* p01 = row1 + static_cast<size_t>(x0) * 4;
    const uint8_t* p11 = row1 + static_cast<size_t>(x1) * 4;

    const float w00 = wx0 * wy0;
    const float w10 = fx * wy0;
    const float w01 = wx0 * fy;
    const float w11 = fx * fy;

    outR = p00[0] * w00 + p10[0] * w10 + p01[0] * w01 + p11[0] * w11;
    outG = p00[1] * w00 + p10[1] * w10 + p01[1] * w01 + p11[1] * w11;
    outB = p00[2] * w00 + p10[2] * w10 + p01[2] * w01 + p11[2] * w11;
    outA = p00[3] * w00 + p10[3] * w10 + p01[3] * w01 + p11[3] * w11;
}

} // namespace

TilePlan buildTilePlan(
    int srcW,
    int srcH,
    int outW,
    int outH,
    int tileSize,
    int tilePad
) {
    TilePlan plan;
    if (srcW <= 0 || srcH <= 0 || outW <= 0 || outH <= 0) {
        return plan;
    }

    const int safeTileSize = std::clamp(tileSize, 64, 1024);
    const int safeTilePad = std::clamp(tilePad, 1, 64);
    // Split padding: outer half is discarded context, inner half overlaps neighbors for cross-fade
    const int featherIn = std::min(safeTilePad / 2, safeTileSize / 4);

    const int tilesX = std::max(1, (srcW + safeTileSize - 1) / safeTileSize);
    const int tilesY = std::max(1, (srcH + safeTileSize - 1) / safeTileSize);

    plan.tilesX = tilesX;
    plan.tilesY = tilesY;
    plan.tiles.reserve(static_cast<size_t>(tilesX) * tilesY);
    plan.rowFlushEndY.resize(static_cast<size_t>(tilesY), outH);

    const double scaleX = static_cast<double>(outW) / static_cast<double>(srcW);
    const double scaleY = static_cast<double>(outH) / static_cast<double>(srcH);

    int maxKeepOutH = 1;
    int prevFlushY = 0;

    for (int ty = 0; ty < tilesY; ++ty) {
        const int coreY0 = ty * safeTileSize;
        const int coreY1 = std::min((ty + 1) * safeTileSize, srcH);

        const int keepY0 = (ty == 0) ? 0 : std::max(0, coreY0 - featherIn);
        const int keepY1 = (ty == tilesY - 1) ? srcH : std::min(srcH, coreY1 + featherIn);

        const int inY0 = std::max(0, coreY0 - safeTilePad);
        const int inY1 = std::min(srcH, coreY1 + safeTilePad);

        const int outKeepY0 = (ty == 0)
            ? 0
            : std::clamp(static_cast<int>(std::floor(keepY0 * scaleY)), 0, outH - 1);
        const int outKeepY1 = (ty == tilesY - 1)
            ? outH
            : std::clamp(static_cast<int>(std::ceil(keepY1 * scaleY)), outKeepY0 + 1, outH);

        const int outFadeTopEnd = (ty == 0)
            ? outKeepY0
            : std::clamp(
                static_cast<int>(std::ceil(std::min(srcH, coreY0 + featherIn) * scaleY)),
                outKeepY0,
                outKeepY1
            );
        const int outFadeBottomStart = (ty == tilesY - 1)
            ? outKeepY1
            : std::clamp(
                static_cast<int>(std::floor(std::max(0, coreY1 - featherIn) * scaleY)),
                outKeepY0,
                outKeepY1
            );

        maxKeepOutH = std::max(maxKeepOutH, outKeepY1 - outKeepY0);

        if (ty == tilesY - 1) {
            plan.rowFlushEndY[static_cast<size_t>(ty)] = outH;
        } else {
            const int nextCoreY0 = (ty + 1) * safeTileSize;
            const int nextKeepY0 = std::max(0, nextCoreY0 - featherIn);
            const int nextOutKeepY0 = std::clamp(static_cast<int>(std::floor(nextKeepY0 * scaleY)), 0, outH - 1);
            const int flushEnd = std::clamp(nextOutKeepY0, prevFlushY, outKeepY1);
            plan.rowFlushEndY[static_cast<size_t>(ty)] = flushEnd;
            prevFlushY = flushEnd;
        }

        for (int tx = 0; tx < tilesX; ++tx) {
            const int coreX0 = tx * safeTileSize;
            const int coreX1 = std::min((tx + 1) * safeTileSize, srcW);

            const int keepX0 = (tx == 0) ? 0 : std::max(0, coreX0 - featherIn);
            const int keepX1 = (tx == tilesX - 1) ? srcW : std::min(srcW, coreX1 + featherIn);

            const int inX0 = std::max(0, coreX0 - safeTilePad);
            const int inX1 = std::min(srcW, coreX1 + safeTilePad);

            const int outKeepX0 = (tx == 0)
                ? 0
                : std::clamp(static_cast<int>(std::floor(keepX0 * scaleX)), 0, outW - 1);
            const int outKeepX1 = (tx == tilesX - 1)
                ? outW
                : std::clamp(static_cast<int>(std::ceil(keepX1 * scaleX)), outKeepX0 + 1, outW);

            const int outFadeLeftEnd = (tx == 0)
                ? outKeepX0
                : std::clamp(
                    static_cast<int>(std::ceil(std::min(srcW, coreX0 + featherIn) * scaleX)),
                    outKeepX0,
                    outKeepX1
                );
            const int outFadeRightStart = (tx == tilesX - 1)
                ? outKeepX1
                : std::clamp(
                    static_cast<int>(std::floor(std::max(0, coreX1 - featherIn) * scaleX)),
                    outKeepX0,
                    outKeepX1
                );

            TileSpec spec;
            spec.inX0 = inX0;
            spec.inY0 = inY0;
            spec.inX1 = inX1;
            spec.inY1 = inY1;
            spec.outKeepX0 = outKeepX0;
            spec.outKeepY0 = outKeepY0;
            spec.outKeepX1 = outKeepX1;
            spec.outKeepY1 = outKeepY1;
            spec.outFadeLeftEnd = outFadeLeftEnd;
            spec.outFadeRightStart = outFadeRightStart;
            spec.outFadeTopEnd = outFadeTopEnd;
            spec.outFadeBottomStart = outFadeBottomStart;

            plan.tiles.push_back(spec);
        }
    }

    plan.bandHeight = std::clamp(maxKeepOutH + 1, 1, outH);
    return plan;
}

BandAccumulator::BandAccumulator(int outW, int bandHeight)
    : outW_(std::max(0, outW)),
      bandHeight_(std::max(1, bandHeight)) {
    if (outW_ <= 0) {
        return;
    }
    const size_t w = static_cast<size_t>(outW_);
    const size_t h = static_cast<size_t>(bandHeight_);
    constexpr size_t kMaxSize = std::numeric_limits<size_t>::max();
    if (w > kMaxSize / 4 || h > (kMaxSize / 4) / w) {
        throw std::bad_alloc();
    }
    buffer_.assign(w * h * 4, 0.0f);
}

void BandAccumulator::accumulateTile(
    const TileSpec& tile,
    int srcW,
    int srcH,
    int outW,
    int outH,
    const float* tileRgb,
    int tileOutW,
    int tileOutH
) {
    if (tileRgb == nullptr ||
        srcW <= 0 || srcH <= 0 ||
        outW <= 0 || outH <= 0 ||
        outW > outW_ ||
        tileOutW <= 0 || tileOutH <= 0 ||
        buffer_.empty()) {
        return;
    }

    const int keepY0 = std::clamp(tile.outKeepY0, 0, outH);
    const int keepY1 = std::clamp(tile.outKeepY1, keepY0, outH);
    const int keepX0 = std::clamp(tile.outKeepX0, 0, outW);
    const int keepX1 = std::clamp(tile.outKeepX1, keepX0, outW);
    if (keepY0 >= keepY1 || keepX0 >= keepX1) {
        return;
    }

    const int inW = std::max(1, tile.inX1 - tile.inX0);
    const int inH = std::max(1, tile.inY1 - tile.inY0);

    const double modelScaleX = static_cast<double>(tileOutW) / static_cast<double>(inW);
    const double modelScaleY = static_cast<double>(tileOutH) / static_cast<double>(inH);

    const double virtualFullW = static_cast<double>(srcW) * modelScaleX;
    const double virtualFullH = static_cast<double>(srcH) * modelScaleY;

    const bool exactOneToOne =
        std::abs(static_cast<double>(outW) - virtualFullW) < 1e-3 &&
        std::abs(static_cast<double>(outH) - virtualFullH) < 1e-3;

    const bool useAreaDownsample =
        !exactOneToOne &&
        (virtualFullW / static_cast<double>(outW) > 1.0 + 1e-3 ||
         virtualFullH / static_cast<double>(outH) > 1.0 + 1e-3);

    const int exactOriginX = static_cast<int>(std::llround(tile.inX0 * modelScaleX));
    const int exactOriginY = static_cast<int>(std::llround(tile.inY0 * modelScaleY));

    const bool hasPrevX = tile.outKeepX0 > 0;
    const bool hasNextX = tile.outKeepX1 < outW;
    const bool hasPrevY = tile.outKeepY0 > 0;
    const bool hasNextY = tile.outKeepY1 < outH;

    const double srcOverOutX = static_cast<double>(srcW) / static_cast<double>(outW);
    const double srcOverOutY = static_cast<double>(srcH) / static_cast<double>(outH);

    for (int oy = keepY0; oy < keepY1; ++oy) {
        const float wy = computeAxisFeatherWeight(
            oy,
            tile.outKeepY0,
            tile.outKeepY1,
            tile.outFadeTopEnd,
            tile.outFadeBottomStart,
            hasPrevY,
            hasNextY
        );

        const int ringY = oy % bandHeight_;
        float* accRow = buffer_.data() + static_cast<size_t>(ringY) * static_cast<size_t>(outW_) * 4;

        const double sy0 = (static_cast<double>(oy) * srcOverOutY - tile.inY0) * modelScaleY;
        const double sy1 = (static_cast<double>(oy + 1) * srcOverOutY - tile.inY0) * modelScaleY;
        const double syCenter = ((static_cast<double>(oy) + 0.5) * srcOverOutY - tile.inY0) * modelScaleY - 0.5;
        const int exactY = std::clamp(oy - exactOriginY, 0, tileOutH - 1);

        for (int ox = keepX0; ox < keepX1; ++ox) {
            const float wx = computeAxisFeatherWeight(
                ox,
                tile.outKeepX0,
                tile.outKeepX1,
                tile.outFadeLeftEnd,
                tile.outFadeRightStart,
                hasPrevX,
                hasNextX
            );

            const float w = std::max(wx * wy, 1e-4f);

            float r = 0.0f;
            float g = 0.0f;
            float b = 0.0f;

            if (exactOneToOne) {
                const int exactX = std::clamp(ox - exactOriginX, 0, tileOutW - 1);
                const float* p = tileRgb + (static_cast<size_t>(exactY) * tileOutW + exactX) * 3;
                r = p[0];
                g = p[1];
                b = p[2];
            } else if (useAreaDownsample) {
                const double sx0 = (static_cast<double>(ox) * srcOverOutX - tile.inX0) * modelScaleX;
                const double sx1 = (static_cast<double>(ox + 1) * srcOverOutX - tile.inX0) * modelScaleX;
                sampleRgbAreaBox(tileRgb, tileOutW, tileOutH, sx0, sy0, sx1, sy1, r, g, b);
            } else {
                const double sxCenter = ((static_cast<double>(ox) + 0.5) * srcOverOutX - tile.inX0) * modelScaleX - 0.5;
                sampleRgbBilinear(tileRgb, tileOutW, tileOutH, sxCenter, syCenter, r, g, b);
            }

            float* dst = accRow + static_cast<size_t>(ox) * 4;
            dst[0] += r * w;
            dst[1] += g * w;
            dst[2] += b * w;
            dst[3] += w;
        }
    }
}

void BandAccumulator::flushRows(
    int yStart,
    int yEnd,
    const uint8_t* srcRgba,
    int srcW,
    int srcH,
    size_t srcStrideBytes,
    uint8_t* dstRgba,
    int outW,
    int outH,
    size_t dstStrideBytes,
    float blendOriginal
) {
    if (buffer_.empty() ||
        srcRgba == nullptr ||
        dstRgba == nullptr ||
        srcW <= 0 || srcH <= 0 ||
        outW <= 0 || outH <= 0 ||
        outW > outW_ ||
        srcStrideBytes < static_cast<size_t>(srcW) * 4 ||
        dstStrideBytes < static_cast<size_t>(outW) * 4) {
        return;
    }

    const float clampedBlend = clampFloat(blendOriginal, 0.0f, 1.0f);
    const float aiFactor = 1.0f - clampedBlend;
    const double srcOverOutX = static_cast<double>(srcW) / static_cast<double>(outW);
    const double srcOverOutY = static_cast<double>(srcH) / static_cast<double>(outH);

    const int safeStart = std::clamp(yStart, 0, outH);
    const int safeEnd = std::clamp(yEnd, safeStart, outH);

    for (int oy = safeStart; oy < safeEnd; ++oy) {
        const int ringY = oy % bandHeight_;
        float* accRow = buffer_.data() + static_cast<size_t>(ringY) * static_cast<size_t>(outW_) * 4;
        uint8_t* dstRow = dstRgba + static_cast<size_t>(oy) * dstStrideBytes;
        const double sy = (static_cast<double>(oy) + 0.5) * srcOverOutY - 0.5;

        for (int ox = 0; ox < outW; ++ox) {
            float* acc = accRow + static_cast<size_t>(ox) * 4;
            const float w = acc[3];

            float origR = 0.0f;
            float origG = 0.0f;
            float origB = 0.0f;
            float origA = 255.0f;
            const double sx = (static_cast<double>(ox) + 0.5) * srcOverOutX - 0.5;
            sampleSourceRgbaBilinear(srcRgba, srcW, srcH, srcStrideBytes, sx, sy, origR, origG, origB, origA);

            float outR = origR;
            float outG = origG;
            float outB = origB;
            uint8_t* outPx = dstRow + static_cast<size_t>(ox) * 4;

            if (origA >= 254.5f) {
                if (w > 1e-6f) {
                    const float invW = 1.0f / w;
                    const float aiR = acc[0] * invW;
                    const float aiG = acc[1] * invW;
                    const float aiB = acc[2] * invW;
                    outR = aiR * aiFactor + origR * clampedBlend;
                    outG = aiG * aiFactor + origG * clampedBlend;
                    outB = aiB * aiFactor + origB * clampedBlend;
                }
                outPx[0] = toByte(outR);
                outPx[1] = toByte(outG);
                outPx[2] = toByte(outB);
                outPx[3] = 255;
            } else if (origA < 0.5f) {
                outPx[0] = 0;
                outPx[1] = 0;
                outPx[2] = 0;
                outPx[3] = 0;
            } else {
                const float invAlpha = 255.0f / origA;
                const float straightOrigR = clampFloat(origR * invAlpha, 0.0f, 255.0f);
                const float straightOrigG = clampFloat(origG * invAlpha, 0.0f, 255.0f);
                const float straightOrigB = clampFloat(origB * invAlpha, 0.0f, 255.0f);

                float straightOutR = straightOrigR;
                float straightOutG = straightOrigG;
                float straightOutB = straightOrigB;

                if (w > 1e-6f) {
                    const float invW = 1.0f / w;
                    const float aiR = acc[0] * invW;
                    const float aiG = acc[1] * invW;
                    const float aiB = acc[2] * invW;
                    straightOutR = aiR * aiFactor + straightOrigR * clampedBlend;
                    straightOutG = aiG * aiFactor + straightOrigG * clampedBlend;
                    straightOutB = aiB * aiFactor + straightOrigB * clampedBlend;
                }

                const float alphaFactor = origA / 255.0f;
                const uint8_t outA = toByte(origA);
                outPx[0] = std::min(outA, toByte(straightOutR * alphaFactor));
                outPx[1] = std::min(outA, toByte(straightOutG * alphaFactor));
                outPx[2] = std::min(outA, toByte(straightOutB * alphaFactor));
                outPx[3] = outA;
            }

            // Clear slot immediately for ring-buffer reuse by later tile rows
            acc[0] = 0.0f;
            acc[1] = 0.0f;
            acc[2] = 0.0f;
            acc[3] = 0.0f;
        }
    }
}

void BandAccumulator::clear() {
    std::vector<float>().swap(buffer_);
    outW_ = 0;
    bandHeight_ = 0;
}

} // namespace upscaler4k
