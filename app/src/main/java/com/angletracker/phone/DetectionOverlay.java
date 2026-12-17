package com.angletracker.phone;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PointF;
import android.util.AttributeSet;
import android.view.View;

import org.opencv.core.Point;

final class DetectionOverlay extends View {
    private final Paint markerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint centerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private ArucoProcessor.FrameResult result;
    private int frameWidth, frameHeight;
    private Matrix imageToView;
    private Point centerPoint, axisTipPoint;

    DetectionOverlay(Context context, AttributeSet attrs) { super(context, attrs); init(); }
    DetectionOverlay(Context context) { super(context); init(); }

    private void init() {
        setWillNotDraw(false);
        markerPaint.setColor(Color.rgb(35, 255, 100));
        markerPaint.setStyle(Paint.Style.STROKE);
        markerPaint.setStrokeWidth(5f);
        centerPaint.setColor(Color.rgb(0, 235, 255));
        centerPaint.setStyle(Paint.Style.STROKE);
        centerPaint.setStrokeWidth(7f);
        labelPaint.setColor(Color.rgb(35, 255, 100));
        labelPaint.setTextSize(42f);
        labelPaint.setFakeBoldText(true);
    }

    void setFrame(ArucoProcessor.FrameResult result, int width, int height, Matrix imageToView,
                  Point center, Point axisTip) {
        this.result = result;
        frameWidth = width;
        frameHeight = height;
        this.imageToView = imageToView == null ? null : new Matrix(imageToView);
        centerPoint = center;
        axisTipPoint = axisTip;
        postInvalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (result == null || frameWidth <= 0 || frameHeight <= 0 || imageToView == null) return;
        for (ArucoProcessor.Observation marker : result.markers) {
            Path path = new Path();
            PointF first = map(marker.corners[0].x, marker.corners[0].y);
            path.moveTo(first.x, first.y);
            for (int i = 1; i < 4; i++) {
                PointF point = map(marker.corners[i].x, marker.corners[i].y);
                path.lineTo(point.x, point.y);
            }
            path.close();
            canvas.drawPath(path, markerPaint);
            canvas.drawText("ID " + marker.id, first.x, Math.max(42, first.y - 12), labelPaint);
        }
        if (centerPoint != null && axisTipPoint != null) {
            PointF center = map(centerPoint.x, centerPoint.y);
            PointF tip = map(axisTipPoint.x, axisTipPoint.y);
            canvas.drawLine(center.x, center.y, tip.x, tip.y, centerPaint);
            canvas.drawCircle(center.x, center.y, 18, centerPaint);
            double angle = Math.atan2(tip.y - center.y, tip.x - center.x);
            float head = 22f;
            canvas.drawLine(tip.x, tip.y, tip.x - head * (float)Math.cos(angle - 0.55),
                    tip.y - head * (float)Math.sin(angle - 0.55), centerPaint);
            canvas.drawLine(tip.x, tip.y, tip.x - head * (float)Math.cos(angle + 0.55),
                    tip.y - head * (float)Math.sin(angle + 0.55), centerPaint);
            canvas.drawText("AXIS CENTER", center.x + 22, center.y - 20, labelPaint);
        }
    }

    private PointF map(double x, double y) {
        float[] point = {(float)x, (float)y};
        imageToView.mapPoints(point);
        return new PointF(point[0], point[1]);
    }
}
