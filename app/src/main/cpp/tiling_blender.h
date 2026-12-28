#pragma once

#include <cstddef>
#include <cstdint>
#include <vector>

namespace upscaler4k {

struct TileSpec {
    // Overlapping blend bounds in final output pixel space
    int outKeepX0 = 0;
    int outKeepY0 = 0;
    int outKeepX1 = 0;
    int outKeepY1 = 0;

    // Padded inference input bounds in source pixel space
    int inX0 = 0;
    int inY0 = 0;
    int inX1 = 0;
    int inY1 = 0;

    // Feather ramp limits in final output pixel space
    int outFadeLeftEnd = 0;
    int outFadeRightStart = 0;
    int outFadeTopEnd = 0;
    int outFadeBottomStart = 0;
};

struct TilePlan {
    int tilesX = 0;
    int tilesY = 0;
    int bandHeight = 0;
    std::vector<TileSpec> tiles;
    std::vector<int> rowFlushEndY;
};

TilePlan buildTilePlan(
    int srcW,
    int srcH,
    int outW,
    int outH,
    int tileSize,
    int tilePad
);

class BandAccumulator {
public:
    BandAccumulator(int outW, int bandHeight);

    void accumulateTile(
        const TileSpec& tile,
        int srcW,
        int srcH,
        int outW,
        int outH,
        const float* tileRgb,
        int tileOutW,
        int tileOutH
    );

    void flushRows(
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
    );

    void clear();

private:
    int outW_ = 0;
    int bandHeight_ = 0;
    // Modulo ring buffer storing [r, g, b, weight] per pixel in [0..bandHeight_ - 1]
    std::vector<float> buffer_;
};

} // namespace upscaler4k
