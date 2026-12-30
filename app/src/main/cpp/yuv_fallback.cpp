#include <cstdint>

// Minimal RGBA8888 to I420 converter kept for devices that reject
// AMediaCodec input surfaces. The zero-copy Surface path never calls it.
extern "C" void framexRgbaToI420(const uint8_t* rgba, int width, int height, int rgbaStride,
                                 uint8_t* yPlane, int yStride, uint8_t* uPlane, int uStride,
                                 uint8_t* vPlane, int vStride) {
    if (!rgba || !yPlane || !uPlane || !vPlane || width <= 0 || height <= 0) {
        return;
    }
    for (int row = 0; row < height; ++row) {
        const uint8_t* src = rgba + row * rgbaStride;
        uint8_t* dstY = yPlane + row * yStride;
        for (int col = 0; col < width; ++col) {
            const int r = src[col * 4 + 0];
            const int g = src[col * 4 + 1];
            const int b = src[col * 4 + 2];
            const int y = (77 * r + 150 * g + 29 * b + 128) >> 8;
            dstY[col] = static_cast<uint8_t>(y + 16 > 235 ? 235 : y + 16);
        }
    }
    for (int row = 0; row < height; row += 2) {
        const uint8_t* src0 = rgba + row * rgbaStride;
        const uint8_t* src1 = rgba + (row + 1 < height ? row + 1 : row) * rgbaStride;
        uint8_t* dstU = uPlane + (row / 2) * uStride;
        uint8_t* dstV = vPlane + (row / 2) * vStride;
        for (int col = 0; col < width; col += 2) {
            const int col1 = col + 1 < width ? col + 1 : col;
            const int r = (src0[col * 4] + src0[col1 * 4] + src1[col * 4] + src1[col1 * 4]) / 4;
            const int g =
                (src0[col * 4 + 1] + src0[col1 * 4 + 1] + src1[col * 4 + 1] + src1[col1 * 4 + 1]) / 4;
            const int b =
                (src0[col * 4 + 2] + src0[col1 * 4 + 2] + src1[col * 4 + 2] + src1[col1 * 4 + 2]) / 4;
            const int u = ((-43 * r - 85 * g + 128 * b + 128) >> 8) + 128;
            const int v = ((128 * r - 107 * g - 21 * b + 128) >> 8) + 128;
            dstU[col / 2] = static_cast<uint8_t>(u < 16 ? 16 : (u > 240 ? 240 : u));
            dstV[col / 2] = static_cast<uint8_t>(v < 16 ? 16 : (v > 240 ? 240 : v));
        }
    }
}
