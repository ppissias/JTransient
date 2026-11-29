#pragma OPENCL FP_CONTRACT OFF

#define TRAIL_WGX 32
#define TRAIL_WGY 8
#define TRAIL_MB 16
#define TRAIL_LMAX 4096

#define TRAIL_PLANE(f) \
    ((f) < bank_size ? b0 + (size_t)(f) * plane_elems \
    : (f) < 2 * bank_size ? b1 + (size_t)((f) - bank_size) * plane_elems \
    : (f) < 3 * bank_size ? b2 + (size_t)((f) - 2 * bank_size) * plane_elems \
    : b3 + (size_t)((f) - 3 * bank_size) * plane_elems)

__kernel __attribute__((reqd_work_group_size(TRAIL_WGX, TRAIL_WGY, 1)))
void shift_stack_blocked(__global const float * restrict b0, __global const float * restrict b1,
                         __global const float * restrict b2, __global const float * restrict b3,
                         __global const SHIFT_T * restrict shifts, __global const int4 * restrict boxes,
                         const int local_block_offset, const int global_block_offset,
                         const int total_motions, const int n, const int bank_size,
                         const int width, const int height, const int x0, const int y0,
                         const int stride, const int rows, const int area,
                         __global float * restrict stacks) {
    const int lx = (int)get_local_id(0);
    const int ly = (int)get_local_id(1);
    const int tid = ly * TRAIL_WGX + lx;
    const int gx = (int)get_global_id(0);
    const int gy = (int)get_global_id(1);
    const int b_rel = (int)get_global_id(2);
    const int blk = local_block_offset + b_rel;
    const int m_base = (global_block_offset + b_rel) * TRAIL_MB;
    const int nm = min(TRAIL_MB, total_motions - m_base);
    if (nm <= 0) return;

    const int wx0 = x0 + (int)get_group_id(0) * TRAIL_WGX;
    const int wy0 = y0 + (int)get_group_id(1) * TRAIL_WGY;
    const int px = wx0 + lx;
    const int py = wy0 + ly;
    const size_t plane_elems = (size_t)width * (size_t)height;

    __local float tile[TRAIL_LMAX];
    __local int sx_l[TRAIL_MB];
    __local int sy_l[TRAIL_MB];

    float sum[TRAIL_MB];
    int cnt[TRAIL_MB];
    for (int j = 0; j < TRAIL_MB; j++) {
        sum[j] = 0.0f;
        cnt[j] = 0;
    }

    for (int f = 0; f < n; f++) {
        const size_t bf = (size_t)blk * (size_t)n + (size_t)f;
        const int4 bx = boxes[bf];
        const int min_x = bx.x;
        const int min_y = bx.y;
        const int lw = TRAIL_WGX + bx.z;
        const int lh = TRAIL_WGY + bx.w;
        __global const float *plane = TRAIL_PLANE(f);

        if (lw * lh <= TRAIL_LMAX) {
            barrier(CLK_LOCAL_MEM_FENCE);
            if (tid < TRAIL_MB) {
                const SHIFT_T d = shifts[bf * TRAIL_MB + (size_t)tid];
                sx_l[tid] = (int)d.x - min_x;
                sy_l[tid] = (int)d.y - min_y;
            }
            const int base_x = wx0 + min_x;
            const int base_y = wy0 + min_y;
            for (int wy = ly; wy < lh; wy += TRAIL_WGY) {
                const int v = base_y + wy;
                const bool valid_y = (v >= 0 && v < height);
                const size_t row_off = valid_y ? (size_t)v * (size_t)width : 0;
                const int tile_row = wy * lw;
                for (int wx = lx; wx < lw; wx += TRAIL_WGX) {
                    const int u = base_x + wx;
                    tile[tile_row + wx] = (valid_y && u >= 0 && u < width)
                            ? plane[row_off + (size_t)u]
                            : NAN;
                }
            }
            barrier(CLK_LOCAL_MEM_FENCE);
            for (int j = 0; j < TRAIL_MB; j++) {
                const float val = tile[(ly + sy_l[j]) * lw + (lx + sx_l[j])];
                if (!isnan(val)) {
                    sum[j] += val;
                    cnt[j]++;
                }
            }
        } else {
            barrier(CLK_LOCAL_MEM_FENCE);
            if (tid < TRAIL_MB) {
                const SHIFT_T d = shifts[bf * TRAIL_MB + (size_t)tid];
                sx_l[tid] = (int)d.x;
                sy_l[tid] = (int)d.y;
            }
            barrier(CLK_LOCAL_MEM_FENCE);
            for (int j = 0; j < TRAIL_MB; j++) {
                const int u = px + sx_l[j];
                const int v = py + sy_l[j];
                if (u >= 0 && v >= 0 && u < width && v < height) {
                    const float val = plane[(size_t)v * (size_t)width + (size_t)u];
                    if (!isnan(val)) {
                        sum[j] += val;
                        cnt[j]++;
                    }
                }
            }
        }
    }

    if (gx < stride && gy < rows) {
        const int p = gy * stride + gx;
        for (int j = 0; j < nm; j++) {
            stacks[(size_t)(b_rel * TRAIL_MB + j) * (size_t)area + (size_t)p] =
                    (2 * cnt[j] >= n) ? sum[j] / sqrt((float)cnt[j]) : -INFINITY;
        }
    }
}

__kernel void shift_stack_simple(__global const float * restrict b0, __global const float * restrict b1,
                                 __global const float * restrict b2, __global const float * restrict b3,
                                 __global const SHIFT_T * restrict shifts,
                                 const int local_block_offset, const int global_block_offset,
                                 const int total_motions, const int n, const int bank_size,
                                 const int width, const int height, const int x0, const int y0,
                                 const int stride, const int area, __global float * restrict stacks) {
    const int p = (int)get_global_id(0), m = (int)get_global_id(1);
    if (p >= area) return;
    const int m_global = global_block_offset * TRAIL_MB + m;
    if (m_global >= total_motions) return;
    const int blk = local_block_offset + m / TRAIL_MB;
    const int lane = m % TRAIL_MB;
    const int x = p % stride + x0, y = p / stride + y0;
    const size_t plane_elems = (size_t)width * (size_t)height;
    float sum = 0.0f;
    int count = 0;
    for (int f = 0; f < n; f++) {
        const SHIFT_T d = shifts[((size_t)blk * (size_t)n + (size_t)f) * TRAIL_MB + (size_t)lane];
        const int u = x + (int)d.x, v = y + (int)d.y;
        if (u < 0 || v < 0 || u >= width || v >= height) continue;
        const float val = TRAIL_PLANE(f)[(size_t)v * (size_t)width + (size_t)u];
        if (!isnan(val)) {
            sum += val;
            count++;
        }
    }
    stacks[(size_t)m * (size_t)area + (size_t)p] = (2 * count >= n) ? sum / sqrt((float)count) : -INFINITY;
}

__kernel void line_peaks(__global const float * restrict stacks, __global const float4 * restrict lines,
                         __global const int * restrict orig_motion,
                         const int from, const int count, const int width, const int height,
                         const int stride, const int area, const int pad,
                         __global float *best, __global int *best_motion) {
    const int px = (int)get_global_id(0);
    const int py = (int)get_global_id(1);
    if (px >= width || py >= height) return;
    const int pixel = py * width + px;
    const int x = px + pad;
    const int y = py + pad;
    float top = best[pixel];
    int winning = best_motion[pixel];
    for (int m = 0; m < count; m++) {
        __global const float *a = stacks + (size_t)m * (size_t)area;
        const float4 line = lines[from + m];
        const int taps = (int)line.z;
        float sum = 0.0f;
        for (int k = 0; k < taps; k++) {
            const float p = k - (taps - 1) * 0.5f;
            const float u = x + p * line.x, v = y + p * line.y;
            const int i = (int)u, j = (int)v, at = j * stride + i;
            const float aa = a[at], ab = a[at + 1], ba = a[at + stride], bb = a[at + stride + 1];
            if (!isfinite(fmin(fmin(aa, ab), fmin(ba, bb)))) { sum = -INFINITY; break; }
            const float lo = aa + (u - i) * (ab - aa), hi = ba + (u - i) * (bb - ba);
            sum += lo + (v - j) * (hi - lo);
        }
        sum *= line.w;
        const int orig = orig_motion[from + m];
        if (sum > top || (sum > -INFINITY && sum == top && orig < winning)) {
            top = sum;
            winning = orig;
        }
    }
    best[pixel] = top;
    best_motion[pixel] = winning;
}
