package com.blurify.lite.core;

/**
 * Minimum-cost assignment (Kuhn-Munkres / Hungarian algorithm), O(n^3).
 * Mirrors the role of services/detection/hungarian.dart in the traced app:
 * it matches detections between consecutive sampled frames when building
 * face tracks. Written from the classic potentials formulation.
 *
 * Input cost matrix is rows x cols (any rectangle). Returns, for each row,
 * the assigned column index, or -1 when the row is assigned to a dummy
 * column (more rows than columns).
 */
public final class Hungarian {
    private Hungarian() {}

    public static int[] assign(double[][] cost) {
        int n = cost.length;
        if (n == 0) return new int[0];
        int m = cost[0].length;
        if (m == 0) {
            int[] none = new int[n];
            java.util.Arrays.fill(none, -1);
            return none;
        }
        int N = Math.max(n, m);
        // 1-indexed square cost matrix; dummy rows/cols get a large cost.
        double[][] a = new double[N + 1][N + 1];
        double big = 1e7;
        for (int i = 1; i <= N; i++) {
            for (int j = 1; j <= N; j++) {
                a[i][j] = big;
            }
        }
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < m; j++) {
                a[i + 1][j + 1] = cost[i][j];
            }
        }
        double[] u = new double[N + 1];
        double[] v = new double[N + 1];
        int[] p = new int[N + 1];
        int[] way = new int[N + 1];
        for (int i = 1; i <= N; i++) {
            p[0] = i;
            int j0 = 0;
            double[] minv = new double[N + 1];
            boolean[] used = new boolean[N + 1];
            java.util.Arrays.fill(minv, Double.POSITIVE_INFINITY);
            do {
                used[j0] = true;
                int i0 = p[j0];
                double delta = Double.POSITIVE_INFINITY;
                int j1 = -1;
                for (int j = 1; j <= N; j++) {
                    if (used[j]) continue;
                    double cur = a[i0][j] - u[i0] - v[j];
                    if (cur < minv[j]) {
                        minv[j] = cur;
                        way[j] = j0;
                    }
                    if (minv[j] < delta) {
                        delta = minv[j];
                        j1 = j;
                    }
                }
                for (int j = 0; j <= N; j++) {
                    if (used[j]) {
                        u[p[j]] += delta;
                        v[j] -= delta;
                    } else {
                        minv[j] -= delta;
                    }
                }
                j0 = j1;
            } while (p[j0] != 0);
            do {
                int j1 = way[j0];
                p[j0] = p[j1];
                j0 = j1;
            } while (j0 != 0);
        }
        int[] result = new int[n];
        java.util.Arrays.fill(result, -1);
        for (int j = 1; j <= N; j++) {
            if (p[j] >= 1 && p[j] <= n && j <= m) {
                result[p[j] - 1] = j - 1;
            }
        }
        return result;
    }
}
