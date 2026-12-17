package com.angletracker.phone;

import org.opencv.android.OpenCVLoader;
import org.opencv.calib3d.Calib3d;
import org.opencv.core.CvType;
import org.opencv.core.Mat;
import org.opencv.core.MatOfDouble;
import org.opencv.core.MatOfPoint2f;
import org.opencv.core.MatOfPoint3f;
import org.opencv.core.Point;
import org.opencv.core.Point3;
import org.opencv.objdetect.ArucoDetector;
import org.opencv.objdetect.DetectorParameters;
import org.opencv.objdetect.Dictionary;
import org.opencv.objdetect.Objdetect;

import java.util.ArrayList;
import java.util.List;

/** OpenCV DICT_4X4_50 detection and square-marker pose estimation for IDs 0-5. */
final class ArucoProcessor {
    static final double MARKER_SIZE_METERS = 0.05;

    static final class CameraModel {
        final double fx, fy, cx, cy;
        final double[] distortion;
        final boolean calibrated;

        CameraModel(double fx, double fy, double cx, double cy, double[] distortion, boolean calibrated) {
            this.fx = fx;
            this.fy = fy;
            this.cx = cx;
            this.cy = cy;
            this.distortion = distortion;
            this.calibrated = calibrated;
        }
    }

    static final class Observation {
        final int id;
        final double angleDegrees;
        final Point[] corners;
        final double[] position;
        final double[] normal;

        Observation(int id, double angleDegrees, Point[] corners, double[] position, double[] normal) {
            this.id = id;
            this.angleDegrees = angleDegrees;
            this.corners = corners;
            this.position = position;
            this.normal = normal;
        }
    }

    static final class FrameResult {
        final List<Observation> markers;
        final int rejectedSquares;

        FrameResult(List<Observation> markers, int rejectedSquares) {
            this.markers = markers;
            this.rejectedSquares = rejectedSquares;
        }
    }

    private ArucoDetector detector;

    ArucoProcessor() {
        if (!OpenCVLoader.initLocal()) throw new IllegalStateException("OpenCV failed to initialize.");
        Dictionary dictionary = Objdetect.getPredefinedDictionary(Objdetect.DICT_4X4_50);
        DetectorParameters parameters = new DetectorParameters();
        parameters.set_minMarkerPerimeterRate(0.01);
        parameters.set_cornerRefinementMethod(Objdetect.CORNER_REFINE_SUBPIX);
        detector = new ArucoDetector(dictionary, parameters);
    }

    FrameResult detect(byte[] grayscale, int width, int height, CameraModel model) {
        Mat image = new Mat(height, width, CvType.CV_8UC1);
        Mat ids = new Mat();
        List<Mat> corners = new ArrayList<>();
        List<Mat> rejected = new ArrayList<>();
        Mat camera = new Mat(3, 3, CvType.CV_64F);
        MatOfDouble distortion = new MatOfDouble(model.distortion);
        MatOfPoint3f objectPoints = null;
        MatOfPoint2f imagePoints = new MatOfPoint2f();
        Mat rvec = new Mat();
        Mat tvec = new Mat();
        Mat rotation = new Mat();
        try {
            image.put(0, 0, grayscale);
            camera.put(0, 0, new double[]{model.fx, 0, model.cx, 0, model.fy, model.cy, 0, 0, 1});
            detector.detectMarkers(image, corners, ids, rejected);
            int detectedCount = (int) ids.total();
            int[] markerIds = new int[detectedCount];
            if (detectedCount > 0) ids.get(0, 0, markerIds);

            double h = MARKER_SIZE_METERS * 0.5;
            objectPoints = new MatOfPoint3f(
                    new Point3(-h, h, 0), new Point3(h, h, 0),
                    new Point3(h, -h, 0), new Point3(-h, -h, 0));
            float[] cornerData = new float[8];
            List<Observation> observations = new ArrayList<>();
            for (int i = 0; i < detectedCount; i++) {
                int id = markerIds[i];
                if (id < 0 || id > 5) continue;
                corners.get(i).get(0, 0, cornerData);
                Point[] points = new Point[4];
                for (int c = 0; c < 4; c++) points[c] = new Point(cornerData[c * 2], cornerData[c * 2 + 1]);
                double angle = Math.toDegrees(Math.atan2(points[0].y - points[1].y, points[1].x - points[0].x));

                imagePoints.fromArray(points);
                boolean poseValid = Calib3d.solvePnP(objectPoints, imagePoints, camera, distortion,
                        rvec, tvec, false, Calib3d.SOLVEPNP_IPPE_SQUARE);
                double[] position = new double[]{Double.NaN, Double.NaN, Double.NaN};
                double[] normal = new double[]{Double.NaN, Double.NaN, Double.NaN};
                if (poseValid) {
                    Calib3d.Rodrigues(rvec, rotation);
                    double[] translation = new double[3];
                    tvec.get(0, 0, translation);
                    position = translation;
                    normal = new double[]{
                            rotation.get(0, 2)[0],
                            rotation.get(1, 2)[0],
                            rotation.get(2, 2)[0]
                    };
                }
                observations.add(new Observation(id, angle, points, position, normal));
            }
            return new FrameResult(observations, rejected.size());
        } finally {
            image.release();
            ids.release();
            camera.release();
            distortion.release();
            if (objectPoints != null) objectPoints.release();
            imagePoints.release();
            rvec.release();
            tvec.release();
            rotation.release();
            for (Mat corner : corners) corner.release();
            for (Mat candidate : rejected) candidate.release();
        }
    }
}
