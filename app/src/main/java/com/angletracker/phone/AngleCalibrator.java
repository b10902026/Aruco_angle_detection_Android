package com.angletracker.phone;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;

/** Learns each top marker's angular offset from frames where marker pairs overlap. */
final class AngleCalibrator {
    private static final int MARKER_COUNT = 6;
    private static final class PairSamples {
        final List<Double> a = new ArrayList<>();
        final List<Double> b = new ArrayList<>();
    }
    private static final class Transform {
        final int sign;
        final double offset;
        Transform(int sign, double offset) { this.sign = sign; this.offset = offset; }
    }
    private static final class Edge {
        final int a, b, sign;
        final double offset;
        Edge(int a, int b, int sign, double offset) { this.a = a; this.b = b; this.sign = sign; this.offset = offset; }
    }

    private final int[] seen = new int[MARKER_COUNT];
    private final Map<Long, PairSamples> pairs = new LinkedHashMap<>();
    private Map<Integer, Transform> transforms = new HashMap<>();
    private int frames;
    private boolean ready;

    boolean isReady() { return ready; }
    int seenCount() { int count = 0; for (int n : seen) if (n > 0) count++; return count; }
    int linkedCount() { return transforms.size(); }
    String linkStatus() {
        StringBuilder out = new StringBuilder("unlinked IDs:");
        boolean any = false;
        for (int id = 0; id < MARKER_COUNT; id++) {
            if (!transforms.containsKey(id)) { out.append(' ').append(id); any = true; }
        }
        return any ? out.toString() : "all IDs connected";
    }

    void reset() {
        Arrays.fill(seen, 0);
        pairs.clear();
        transforms.clear();
        frames = 0;
        ready = false;
    }

    void addFrame(Map<Integer, Double> frame) {
        if (ready) return;
        frames++;
        List<Integer> ids = new ArrayList<>(frame.keySet());
        Collections.sort(ids);
        for (int id : ids) if (id >= 0 && id < MARKER_COUNT) seen[id]++;
        for (int i = 0; i < ids.size(); i++) {
            for (int j = i + 1; j < ids.size(); j++) {
                int a = ids.get(i), b = ids.get(j);
                if (a < 0 || b >= MARKER_COUNT) continue;
                long key = key(a, b);
                PairSamples sample = pairs.computeIfAbsent(key, ignored -> new PairSamples());
                if (sample.a.size() >= 1200) {
                    sample.a.remove(0);
                    sample.b.remove(0);
                }
                sample.a.add(frame.get(a));
                sample.b.add(frame.get(b));
            }
        }
        // Re-evaluate every frame. A temporary bad fit must not become a
        // permanent edge (the old implementation latched edges forever).
        rebuild();
    }

    List<Double> normalize(Map<Integer, Double> frame) {
        List<Double> result = new ArrayList<>();
        for (Map.Entry<Integer, Double> entry : frame.entrySet()) {
            Transform transform = transforms.get(entry.getKey());
            if (transform != null) result.add(wrap(transform.sign * entry.getValue() + transform.offset));
        }
        return result;
    }

    private void rebuild() {
        Map<Long, Transform> edges = new LinkedHashMap<>();
        for (Map.Entry<Long, PairSamples> entry : pairs.entrySet()) {
            PairSamples samples = entry.getValue();
            if (samples.a.size() < 6 || motion(samples.a) < 8 || motion(samples.b) < 8) continue;
            Fit plus = fit(samples.a, samples.b, 1);
            Fit minus = fit(samples.a, samples.b, -1);
            Fit best = plus.error <= minus.error ? plus : minus;
            double second = Math.max(plus.error, minus.error);
            if (best.error <= 8 && second - best.error >= 0.5) {
                edges.put(entry.getKey(), new Transform(best.sign, best.offset));
            }
        }

        List<List<Edge>> graph = new ArrayList<>();
        for (int i = 0; i < MARKER_COUNT; i++) graph.add(new ArrayList<>());
        for (Map.Entry<Long, Transform> entry : edges.entrySet()) {
            int a = (int) (entry.getKey() >>> 32), b = (int) (long) entry.getKey();
            Transform t = entry.getValue();
            graph.get(a).add(new Edge(a, b, t.sign, t.offset));
            graph.get(b).add(new Edge(b, a, t.sign, -t.sign * t.offset));
        }

        Map<Integer, Transform> map = new HashMap<>();
        map.put(0, new Transform(1, 0));
        Queue<Integer> queue = new ArrayDeque<>();
        queue.add(0);
        while (!queue.isEmpty()) {
            int id = queue.remove();
            Transform current = map.get(id);
            for (Edge edge : graph.get(id)) {
                if (!map.containsKey(edge.b)) {
                    map.put(edge.b, new Transform(current.sign * edge.sign,
                            wrap(current.offset + current.sign * edge.offset)));
                    queue.add(edge.b);
                }
            }
        }
        transforms = map;
        ready = transforms.size() == MARKER_COUNT;
        for (int n : seen) if (n < 10) ready = false;
    }

    static double circularMean(List<Double> values) {
        double s = 0, c = 0;
        for (double value : values) {
            double radians = Math.toRadians(value);
            s += Math.sin(radians);
            c += Math.cos(radians);
        }
        return Math.toDegrees(Math.atan2(s, c));
    }

    static double wrap(double value) {
        double result = (value + 180) % 360;
        if (result < 0) result += 360;
        return result - 180;
    }

    private static long key(int a, int b) { return ((long) a << 32) | (b & 0xffffffffL); }

    private static final class Fit {
        final int sign;
        final double offset, error;
        Fit(int sign, double offset, double error) { this.sign = sign; this.offset = offset; this.error = error; }
    }

    private static Fit fit(List<Double> a, List<Double> b, int sign) {
        List<Double> residuals = new ArrayList<>();
        for (int i = 0; i < a.size(); i++) residuals.add(wrap(a.get(i) - sign * b.get(i)));
        double offset = circularMean(residuals);
        List<Double> errors = new ArrayList<>();
        for (double residual : residuals) errors.add(Math.abs(wrap(residual - offset)));
        Collections.sort(errors);
        return new Fit(sign, offset, errors.get(errors.size() / 2));
    }

    private static double motion(List<Double> values) {
        double sum = 0, min = 0, max = 0, previous = values.get(0);
        for (int i = 1; i < values.size(); i++) {
            sum += wrap(values.get(i) - previous);
            previous = values.get(i);
            min = Math.min(min, sum);
            max = Math.max(max, sum);
        }
        return max - min;
    }
}
