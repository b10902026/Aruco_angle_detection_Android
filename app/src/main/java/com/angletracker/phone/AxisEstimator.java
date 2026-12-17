package com.angletracker.phone;

import java.util.ArrayList;
import java.util.List;

/** Estimates the turntable axis afresh from the markers visible in each frame. */
final class AxisEstimator {
    static final class Vec3 {
        final double x, y, z;
        Vec3(double x, double y, double z) { this.x = x; this.y = y; this.z = z; }
        Vec3 add(Vec3 b) { return new Vec3(x + b.x, y + b.y, z + b.z); }
        Vec3 sub(Vec3 b) { return new Vec3(x - b.x, y - b.y, z - b.z); }
        Vec3 mul(double s) { return new Vec3(x * s, y * s, z * s); }
        double dot(Vec3 b) { return x * b.x + y * b.y + z * b.z; }
        double norm() { return Math.sqrt(dot(this)); }
        Vec3 unit() { double n = norm(); return n < 1e-9 ? new Vec3(0, 0, 1) : mul(1 / n); }
        Vec3 cross(Vec3 b) { return new Vec3(y * b.z - z * b.y, z * b.x - x * b.z, x * b.y - y * b.x); }
    }

    private static final class Vec2 {
        final double x, y;
        Vec2(double x, double y) { this.x = x; this.y = y; }
        Vec2 sub(Vec2 b) { return new Vec2(x - b.x, y - b.y); }
        double norm() { return Math.hypot(x, y); }
    }

    private Vec3 center;
    private Vec3 axis;
    private String status = "show at least 3 top markers";

    boolean isReady() { return center != null && axis != null; }
    Vec3 center() { return center; }
    Vec3 axis() { return axis; }
    String status() { return status; }

    void reset() {
        center = null;
        axis = null;
        status = "show at least 3 top markers";
    }

    /**
     * All inputs come from the same camera frame. This is important: fitting
     * their instantaneous 3D circle makes the displayed center follow camera
     * translation and rotation instead of retaining old camera coordinates.
     */
    void addFrame(List<ArucoProcessor.Observation> observations) {
        List<Vec3> positions = new ArrayList<>();
        for (ArucoProcessor.Observation observation : observations) {
            if (observation.id < 0 || observation.id > 5 ||
                    !finite(observation.position)) continue;
            positions.add(vector(observation.position));
        }
        if (positions.size() < 3) {
            center = null;
            axis = null;
            status = "axis waiting: need 3+ visible top markers (now " + positions.size() + ")";
            return;
        }

        // Estimate the table plane from marker centers, not by averaging the
        // per-marker PnP normals. A square's planar pose can have two plausible
        // solutions at steep viewing angles, which tilted the averaged axis.
        Vec3 n = estimatePlaneNormal(positions);
        if (n == null) {
            center = null;
            axis = null;
            status = "axis waiting: visible marker centers are nearly collinear";
            return;
        }
        // Plane normal sign is ambiguous; choose the one pointing toward camera.
        if (n.z > 0) n = n.mul(-1);
        Vec3 basisX = n.cross(new Vec3(0, 0, 1));
        if (basisX.norm() < 0.1) basisX = n.cross(new Vec3(1, 0, 0));
        basisX = basisX.unit();
        Vec3 basisY = n.cross(basisX).unit();

        Vec3 mean3 = new Vec3(0, 0, 0);
        for (Vec3 p : positions) mean3 = mean3.add(p);
        mean3 = mean3.mul(1.0 / positions.size());
        List<Vec2> projected = new ArrayList<>();
        for (Vec3 p : positions) projected.add(new Vec2(p.dot(basisX), p.dot(basisY)));
        Vec2 circleCenter = fitCircleCenter(projected);
        if (circleCenter == null) {
            center = null;
            axis = null;
            status = "axis waiting: marker positions do not define a stable circle";
            return;
        }

        Vec3 candidate = basisX.mul(circleCenter.x).add(basisY.mul(circleCenter.y))
                .add(n.mul(mean3.dot(n)));
        // Reject obvious outliers, but do not hold a stale camera-space result.
        double radius = 0, squaredError = 0;
        List<Double> circleAngles = new ArrayList<>();
        for (Vec2 p : projected) radius += p.sub(circleCenter).norm();
        radius /= projected.size();
        for (Vec2 p : projected) {
            squaredError += Math.pow(p.sub(circleCenter).norm() - radius, 2);
            double angle = Math.toDegrees(Math.atan2(p.y - circleCenter.y, p.x - circleCenter.x));
            if (angle < 0) angle += 360;
            circleAngles.add(angle);
        }
        circleAngles.sort(Double::compareTo);
        double largestGap = 360 - circleAngles.get(circleAngles.size() - 1) + circleAngles.get(0);
        for (int i = 1; i < circleAngles.size(); i++)
            largestGap = Math.max(largestGap, circleAngles.get(i) - circleAngles.get(i - 1));
        double coverage = 360 - largestGap;
        double rms = Math.sqrt(squaredError / projected.size());
        if (!Double.isFinite(rms) || radius < 0.02 || radius > 1.0 || coverage < 120 || rms > 0.015) {
            center = null;
            axis = null;
            status = String.format(java.util.Locale.US,
                    "axis waiting: circle fit error %.0f mm", rms * 1000);
            return;
        }

        // Do not blend camera-space estimates across frames: when the camera
        // moves, coordinates from the previous frame are in a different basis.
        center = candidate;
        axis = n;
        status = String.format(java.util.Locale.US,
                "axis live from %d markers | circle RMS %.0f mm", positions.size(), rms * 1000);
    }

    private static Vec2 fitCircleCenter(List<Vec2> points) {
        if (points.size() < 3) return null;
        double[][] m = new double[3][4];
        for (Vec2 p : points) {
            double[] row = {p.x, p.y, 1};
            double rhs = -(p.x * p.x + p.y * p.y);
            for (int r = 0; r < 3; r++) {
                for (int c = 0; c < 3; c++) m[r][c] += row[r] * row[c];
                m[r][3] += row[r] * rhs;
            }
        }
        double[] solution = solve(m);
        if (solution == null) return null;
        Vec2 center = new Vec2(-solution[0] * 0.5, -solution[1] * 0.5);
        double radiusSquared = center.x * center.x + center.y * center.y - solution[2];
        return radiusSquared > 0 ? center : null;
    }

    private static Vec3 estimatePlaneNormal(List<Vec3> points) {
        Vec3 best = null;
        double bestArea = 0;
        for (int i = 0; i < points.size(); i++) {
            for (int j = i + 1; j < points.size(); j++) {
                for (int k = j + 1; k < points.size(); k++) {
                    Vec3 cross = points.get(j).sub(points.get(i)).cross(points.get(k).sub(points.get(i)));
                    double area = cross.norm();
                    if (area > bestArea) { best = cross; bestArea = area; }
                }
            }
        }
        return bestArea < 1e-5 ? null : best.unit();
    }

    private static double[] solve(double[][] m) {
        for (int col = 0; col < 3; col++) {
            int pivot = col;
            for (int row = col + 1; row < 3; row++)
                if (Math.abs(m[row][col]) > Math.abs(m[pivot][col])) pivot = row;
            if (Math.abs(m[pivot][col]) < 1e-10) return null;
            double[] swap = m[col]; m[col] = m[pivot]; m[pivot] = swap;
            double divisor = m[col][col];
            for (int c = col; c < 4; c++) m[col][c] /= divisor;
            for (int row = 0; row < 3; row++) {
                if (row == col) continue;
                double factor = m[row][col];
                for (int c = col; c < 4; c++) m[row][c] -= factor * m[col][c];
            }
        }
        return new double[]{m[0][3], m[1][3], m[2][3]};
    }

    private static Vec3 vector(double[] a) { return new Vec3(a[0], a[1], a[2]); }
    private static boolean finite(double[] a) {
        return a != null && a.length >= 3 && Double.isFinite(a[0]) &&
                Double.isFinite(a[1]) && Double.isFinite(a[2]);
    }
}
