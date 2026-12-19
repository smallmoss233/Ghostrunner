package mosslib.core.bedrock;

import org.joml.Matrix4f;
import org.joml.Vector3f;

/**
 * 几何体的轴对齐包围盒（AABB）计算。
 *
 * <p><b>为什么需要它</b>：立方体的 {@code origin} 是<b>骨骼本地坐标</b>，
 * 不是模型坐标。只把所有 cube 的 origin/size 取极值（忽略骨骼 pivot 链与
 * 骨骼旋转）会算错中心——例如某个资产的骨骼 pivot 位于 {@code [0, 22.2, 0]}，
 * 忽略它会让 UI 预览里的模型明显偏移、缩放不合适。
 *
 * <p>实际数学在 {@link BedrockPose} 里（每个骨骼解析位姿、每个 cube 变换
 * 角点），本类只负责"遍历骨骼并累加"。各使用方（UI 预览、控件碰撞箱等）
 * 与本类共用同一份变换实现，因此预览尺寸与碰撞箱不会互相漂移。
 */
public final class BoundingBox {

    private BoundingBox() {}

    /**
     * 轴对齐包围盒。
     *
     * <p>坐标为模型空间——即已经 {@link BedrockAxes} 转换、与渲染相同的坐标系。
     * 单位与模型一致（像素，16 = 1 格）。
     *
     * @param minX X 下界
     * @param minY Y 下界
     * @param minZ Z 下界
     * @param maxX X 上界
     * @param maxY Y 上界
     * @param maxZ Z 上界
     */
    public record Box(float minX, float minY, float minZ, float maxX, float maxY, float maxZ) {

        public float centerX() { return (minX + maxX) * 0.5f; }
        public float centerY() { return (minY + maxY) * 0.5f; }
        public float centerZ() { return (minZ + maxZ) * 0.5f; }

        public float sizeX() { return maxX - minX; }
        public float sizeY() { return maxY - minY; }
        public float sizeZ() { return maxZ - minZ; }

        /**
         * 最长边。
         *
         * <p>由 {@link BoundingBox#of} 返回的盒不会为空（空几何体回退到
         * {@link #unit()}），因此该值恒为非负；自行构造的盒若 {@code min > max}
         * （即 {@link #isEmpty()} 为 true），返回值是负数——本方法不做空盒特判。
         */
        public float maxSize() {
            return Math.max(sizeX(), Math.max(sizeY(), sizeZ()));
        }

        /** 任一轴 {@code max < min} 即视为空。注意：三轴 {@code min == max} 的零尺寸盒<b>不</b>算空。 */
        public boolean isEmpty() {
            return maxX < minX || maxY < minY || maxZ < minZ;
        }

        /** 兜底盒：中心在原点、边长 1。用于空几何体或 {@code geo == null}，避免调用方除零。 */
        public static Box unit() {
            return new Box(-0.5f, -0.5f, -0.5f, 0.5f, 0.5f, 0.5f);
        }
    }

    /**
     * 计算几何体的静态包围盒（使用骨骼自带的静态旋转，不含动画）。
     *
     * @param geo 几何模型；{@code null} 时返回 {@link Box#unit()}
     */
    public static Box of(BedrockGeometryModel geo) {
        return of(geo, null, 0f);
    }

    /**
     * 计算几何体在某个动画时刻的包围盒。
     *
     * <p>每个 cube 的 8 个角经骨骼位姿变换后取极值——对长方体这是<b>精确</b>的
     * （极值点必在角点上），带旋转的 cube 也能得到正确的 AABB。
     * 三轴全 0 的退化 cube 被跳过（见 {@link BedrockPose#isDegenerate}）；
     * 单轴为 0 的平面片仍参与计算。
     *
     * @param geo 几何模型；{@code null} 时返回 {@link Box#unit()}
     * @param anim 当前动画；{@code null} 表示只用静态姿态
     * @param time 动画时间（秒）
     * @return 包围盒；几何体没有任何可见 cube 时返回 {@link Box#unit()}
     */
    public static Box of(BedrockGeometryModel geo, BedrockAnimationModel.Animation anim, float time) {
        if (geo == null) return Box.unit();

        BedrockPose.AabbAccumulator acc = new BedrockPose.AabbAccumulator();
        Matrix4f parentPose = new Matrix4f(); // 恒等矩阵；walk 对它只读，可跨根骨骼复用
        Matrix4f scratch = new Matrix4f();    // includeCube 的暂存矩阵，单次调用内使用，可复用
        Vector3f temp = new Vector3f();       // includeCube 的暂存向量，同上

        for (BedrockGeometryModel.Bone root : geo.rootBones()) {
            walk(root, null, parentPose, anim, time, acc, scratch, temp);
        }
        if (acc.isEmpty()) return Box.unit();
        return new Box(acc.minX(), acc.minY(), acc.minZ(), acc.maxX(), acc.maxY(), acc.maxZ());
    }

    /**
     * 递归：解析骨骼位姿，把它的 cube 并入累加器，再递归子骨骼。
     *
     * @param parentPivot 父骨骼 pivot；根骨骼传 {@code null}
     * @param parentPose 父骨骼的模型空间位姿；<b>只读</b>，本方法不会修改它
     */
    private static void walk(BedrockGeometryModel.Bone bone, Vector3f parentPivot, Matrix4f parentPose,
                             BedrockAnimationModel.Animation anim, float time,
                             BedrockPose.AabbAccumulator acc, Matrix4f scratch, Vector3f temp) {
        BedrockPose.BoneState state = BedrockPose.resolve(bone, anim, time);
        // 必须每层新建矩阵，不能把 parentPose 传给 applyBone 当 dest：
        // applyBone 会就地改写 dest，同一实例会污染父位姿，
        // 之后传给兄弟骨骼的父位姿就是错的（见 BedrockPose.applyBone 的 dest 契约）
        Matrix4f bonePose = new Matrix4f();
        BedrockPose.applyBone(bonePose, parentPose, state, parentPivot);

        for (BedrockGeometryModel.Cube cube : bone.cubes()) {
            acc.includeCube(bonePose, cube, state.pivot(), scratch, temp);
        }
        for (BedrockGeometryModel.Bone child : bone.children()) {
            walk(child, state.pivot(), bonePose, anim, time, acc, scratch, temp);
        }
    }
}