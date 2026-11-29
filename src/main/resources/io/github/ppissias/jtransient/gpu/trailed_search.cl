#pragma OPENCL FP_CONTRACT OFF

__kernel void shift_stack(__global const float *frames, __global const uchar *coverage,
                          __global const int2 *shifts, int n, int width, int height,
                          int x0, int y0, int stride, int area, __global float *stacks) {
    int p = get_global_id(0), m = get_global_id(1);
    int x = p % stride + x0, y = p / stride + y0;
    float sum = 0.0f;
    int count = 0;
    for (int f = 0; f < n; f++) {
        int2 d = shifts[m*n+f];
        int u = x+d.x, v = y+d.y;
        if (u < 0 || v < 0 || u >= width || v >= height) continue;
        int index = v*width+u;
        if (coverage[index]) {
            sum += frames[f*width*height+index];
            count++;
        }
    }
    stacks[m*area+p] = (2*count >= n) ? sum / sqrt((float)count) : -INFINITY;
}

__kernel void line_peaks(__global const float *stacks, __global const float4 *lines, int from, int count,
                         int width, int stride, int area, int pad,
                         __global float *best, __global int *best_motion) {
    int pixel = get_global_id(0), x = pixel % width + pad, y = pixel / width + pad;
    float top = best[pixel];
    int winning = best_motion[pixel];
    for (int m = 0; m < count; m++) {
        __global const float *a = stacks + m*area;
        float4 line = lines[m];
        int n = (int)line.z;
        float sum = 0.0f;
        for (int k = 0; k < n; k++) {
            float p = k - (n-1)*0.5f;
            float u = x+p*line.x, v = y+p*line.y;
            int i = (int)u, j = (int)v, at = j*stride+i;
            float aa = a[at], ab = a[at+1], ba = a[at+stride], bb = a[at+stride+1];
            if (!isfinite(fmin(fmin(aa, ab), fmin(ba, bb)))) { sum = -INFINITY; break; }
            float lo = aa+(u-i)*(ab-aa), hi = ba+(u-i)*(bb-ba);
            sum += lo+(v-j)*(hi-lo);
        }
        sum *= line.w;
        if (sum > top) { top = sum; winning = from + m; }
    }
    best[pixel] = top;
    best_motion[pixel] = winning;
}
