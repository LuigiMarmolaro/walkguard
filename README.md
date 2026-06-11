# WalkGuard

WalkGuard is an Android app that helps blind pedestrians avoid walking into
people. It watches the path ahead through the phone's back camera, detects
pedestrians with YOLOv8-pose, and warns the user with speech and vibration
when a collision is likely.

The core idea: not every person ahead is an obstacle. Someone walking toward
you can see you and will step aside, so warning about them is just noise. The
dangerous case is a *stationary* person in your path while you are walking,
because nobody is going to react. WalkGuard only warns in that case (and when
you are overtaking someone from behind, who also can't see you).

## How it works

Estimating motion from a single camera is the interesting problem here. You
can't measure speed directly, but you can combine several weaker signals:

**1. Detection and pose.** Every camera frame goes through YOLOv8n-pose
(TFLite, fp16, 320x320 input), which returns a bounding box and 17 COCO
keypoints per person. Inference runs on the GPU delegate where supported,
otherwise CPU. See
[`YoloV8Detector.kt`](app/src/main/java/com/walkguard/detection/YoloV8Detector.kt).

**2. Distance.** Classic pinhole model, but measured against the skeletal
torso length (shoulder midpoint to hip midpoint, ~0.50 m on an adult) rather
than the bounding box. Torso length doesn't change when the person raises an
arm, spreads their legs mid-stride, sits down, or walks partially out of
frame, all of which break box-height-based estimates. The focal length in
pixels is computed from the actual lens intrinsics via Camera2. Box height and
width remain as fallbacks when keypoints are weak.
See [`DistanceEstimator.kt`](app/src/main/java/com/walkguard/logic/DistanceEstimator.kt).

**3. Tracking.** A small greedy IoU tracker keeps a per-person history of
distance and pose. A least-squares fit over the last ~1.5 s of distances gives
the closing speed.
See [`PersonTracker.kt`](app/src/main/java/com/walkguard/tracking/PersonTracker.kt).

**4. Gait.** Is this person walking at all? The horizontal distance between
their ankles, normalized by torso length so it is scale-invariant, oscillates
at step frequency for a walker and stays flat for someone standing. The
standard deviation over a ~1.8 s window separates the two reliably, with
hysteresis so the state doesn't flicker.
See [`GaitDetector.kt`](app/src/main/java/com/walkguard/logic/GaitDetector.kt).

**5. Facing direction.** A person facing the camera has their left shoulder on
the image's right side; seen from behind, the order flips. This distinguishes
"walking toward me" from "walking away from me while I catch up".

**6. The user's own speed.** Step-detector cadence times stride length, with
an accelerometer fallback. No walking, no warnings: if the user is standing
still, no collision is possible.
See [`WalkSensor.kt`](app/src/main/java/com/walkguard/logic/WalkSensor.kt).

**7. Decision.** For each tracked person that is actually converging with the
user and inside a +-0.8 m corridor along the walking direction
([`CollisionAnalyzer.kt`](app/src/main/java/com/walkguard/logic/CollisionAnalyzer.kt)):

| Pose evidence | Verdict |
|---|---|
| No gait (standing still) | Obstacle: warn by time-to-collision |
| Walking, facing the user | Sighted pedestrian: ignore |
| Walking, back turned | Being overtaken, can't see the user: warn |
| Legs occluded / ambiguous | Kinematic fallback (below) |

The fallback when pose evidence is inconclusive: a stationary person closes at
roughly the user's own walking speed, while an approaching walker closes
clearly faster (user speed + their speed). Closing speed minus user speed
above +0.55 m/s means approaching walker, ignore; otherwise treat as
stationary.

## Alerts

All feedback is non-visual:

| Situation | Vibration | Speech |
|---|---|---|
| Obstacle, TTC < 4 s | double short buzz | "Person ahead, N meters" (every 3 s) |
| TTC < 1.8 s or under 2 m | two long buzzes | "Stop! Person N meters ahead" (interrupts) |
| Threat gone | single short buzz | "Path clear" |

The UI is a single full-screen toggle button, TalkBack friendly. The camera
preview with boxes, skeleton dots and per-person labels (track id, distance,
closing speed, `walk`/`still`, `>me`/`<away`) is only there for sighted
testers and is excluded from accessibility.

## Build and install

```bash
./gradlew assembleDebug
adb install app/build/outputs/apk/debug/app-debug.apk
```

Requires Android 8.0+ and a device with a back camera. Permissions: camera
(detection) and activity recognition (step detector).

The TFLite model is bundled at
`app/src/main/assets/yolov8n-pose_float16.tflite`. To regenerate it:

```bash
pip install ultralytics tensorflow
yolo export model=yolov8n-pose.pt format=tflite half=True imgsz=320
cp yolov8n-pose_saved_model/yolov8n-pose_float16.tflite app/src/main/assets/
```

## Field test checklist

1. Stand still facing a person: no warning (you aren't walking).
2. Walk toward a standing person: warning at 5-7 m, urgent inside ~2 m.
3. Have someone walk toward you while you walk: no warning.
4. Walk past a person standing >0.8 m off your line: no warning.
5. Slowly overtake someone walking away from you: warning.

## Tuning

Every threshold is a named constant at the top of its class: corridor width,
TTC levels and the approach margin in `CollisionAnalyzer`, the gait stddev
thresholds in `GaitDetector`, stride length in `WalkSensor`. The debug overlay
shows the live values these decisions are based on, which makes tuning on a
real walk straightforward.

## Limitations

This is an assistive aid, **not** a safety device. Do not rely on it as a
replacement for a cane or guide dog.

- Monocular distance is approximate; +-20% error is normal. Children have
  shorter torsos than the adult prior, so their distance reads long, but gait
  analysis still classifies a stationary child correctly as an obstacle.
- By design, people walking toward the user are never warned about, including
  the ones staring at their phone who won't actually step aside.
- Only people are detected. Poles, walls, curbs and glass doors are invisible.
- The phone must face forward, roughly upright, with the lens unobstructed.
  A chest harness or lanyard works well.
- Low light degrades detection recall significantly.
- Detection stops when the screen locks; there is no foreground service yet.

## License

MIT
