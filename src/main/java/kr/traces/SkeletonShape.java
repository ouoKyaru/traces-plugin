package kr.traces;

/**
 * 누운 해골의 뼈 배치. along = 몸 가운데에서 머리 쪽(+)으로, side = 오른쪽(+)으로(블록).
 * 배열 순서가 부식될 때 사라지는 순서다(끝부터, 해골은 맨 마지막).
 */
final class SkeletonShape {

    record Bone(double along, double side, boolean acrossBody, float scale, boolean skull) {}

    static final Bone[] BONES = {
            new Bone(-0.62, -0.13, false, 0.50f, false), // 왼 정강이
            new Bone(-0.62, 0.13, false, 0.50f, false),  // 오른 정강이
            new Bone(-0.02, -0.40, false, 0.42f, false), // 왼 아래팔
            new Bone(-0.02, 0.40, false, 0.42f, false),  // 오른 아래팔
            new Bone(-0.26, -0.12, false, 0.50f, false), // 왼 허벅지
            new Bone(-0.26, 0.12, false, 0.50f, false),  // 오른 허벅지
            new Bone(0.36, -0.37, false, 0.42f, false),  // 왼 위팔
            new Bone(0.36, 0.37, false, 0.42f, false),   // 오른 위팔
            new Bone(0.02, 0.0, true, 0.45f, false),     // 골반
            new Bone(0.28, 0.0, true, 0.52f, false),     // 아래 갈비
            new Bone(0.48, 0.0, true, 0.58f, false),     // 위 갈비
            new Bone(0.32, 0.0, false, 0.60f, false),    // 등뼈
            new Bone(0.76, 0.0, false, 0.90f, true),     // 해골
    };

    private SkeletonShape() {}
}
