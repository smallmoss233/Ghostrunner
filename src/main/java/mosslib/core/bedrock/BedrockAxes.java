package mosslib.core.bedrock;

import org.joml.Vector3f;

/**
 * Bedrock / Blockbench 坐标 → Minecraft 坐标的<b>唯一</b>转换定式。
 *
 * <p>所有轴向语义只在这里定义一次。旧版把同一件事散落在解析器、缓存、
 * 渲染器等多处且互相矛盾，结果是"每遇到一个方向不对的模型就随手再取反
 * 一个轴"。修改任何轴向语义前先读完本类，不要在调用点打补丁。
 *
 * <h2>两个坐标系</h2>
 * <ul>
 * <li><b>Bedrock</b>：左手系。+X 右、+Y 上、+Z 前（模型面对 +Z）。</li>
 * <li><b>Minecraft</b>：右手系。+X 东、+Y 上、+Z 南。</li>
 * </ul>
 *
 * @param mirrorGeometry 几何是否应用 X 镜像（见 {@link #applyBone} / {@link #applyCube}）
 * @param mirrorAnimation 动画转换是否启用。实际行为：位移做 X 镜像
 *   {@code (-px, py, pz)}，旋转做 {@code (-rx, -ry, rz)}——两者并不同源，
 *   见 {@link #applyAnimationRotation}
 */
public record BedrockAxes(boolean mirrorGeometry, boolean mirrorAnimation) {

    /**
     * 生产定式：几何 X 镜像、动画转换启用。
     *
     * <p>cube 的固定 {@code XYZ} 定序（先 X → 再 Y → 最后 Z）与
     * {@link #applyCube} 里的 {@code (-x, -y, z)} 反变换是配套的，两者
     * 共同构成完整还原路径——详见 {@link BedrockRenderMath} 类文档。
     */
    public static final BedrockAxes DEFAULT = new BedrockAxes(true, true);

    /** 完全不转换。用于单元测试里对照原始 JSON 数据。 */
    public static final BedrockAxes IDENTITY = new BedrockAxes(false, false);

    /** 动画转换是否启用（供动画采样侧查询）。 */
    public boolean mirrorsAnimation() {
        return mirrorAnimation;
    }

    // =========================================================
    // 骨骼
    // =========================================================

    /**
     * 就地转换骨骼的 pivot 与 rotation：pivot 做 X 镜像，rotation 取
     * X 镜像的共轭 {@code (x, -y, -z)}。
     *
     * <p>单轴时 {@code M·Rx·M = Rx}、{@code M·Ry·M = Ry(-θ)}、
     * {@code M·Rz·M = Rz(-θ)}，且共轭对乘积分配，故对任意定序都成立。
     */
    public void applyBone(Vector3f pivot, Vector3f rotation) {
        if (!mirrorGeometry) return;
        pivot.set(-pivot.x(), pivot.y(), pivot.z());
        rotation.set(rotation.x(), -rotation.y(), -rotation.z());
    }

    // =========================================================
    // 立方体
    // =========================================================

    /**
     * 就地转换 cube 的几何：origin 做 X 镜像，pivot 同步，rotation 施加
     * 导出反变换。
     *
     * <p><b>调用顺序</b>：必须已经完成 inflate——若在膨胀前镜像，膨胀量
     * 会把模型整体推偏。镜像通过 {@code -(origin.x + size.x)} 把
     * {@code [x0, x1]} 映射为 {@code [-x1, -x0]}。
     *
     * <p><b>rotation 那行</b>：对 cube 的 {@code rotation} 应用
     * {@code (-x, -y, z)}。这不是几何镜像——它是 Blockbench 从
     * {@code .bbmodel} 导出 JSON 时所做的变换本身（自逆），在此重做一次
     * 即恢复 Blockbench 内部值；之后按
     * {@link BedrockRenderMath#cubeRotationEuler} 的固定 {@code XYZ} 定序
     * 组合即得原姿态，两者缺一不可。该导出变换由逐 cube 对照
     * {@code .bbmodel} 与导出 JSON 得出（单轴与三轴 cube 均一致）。
     *
     * @param mirror <b>本方法未使用</b>：Blockbench 的 mirror 只翻转 U
     *   （见 {@link BedrockGeometryModel.Cube}），不影响顶点位置；
     *   参数保留仅为与解析调用点签名对齐
     */
    public void applyCube(Vector3f origin, Vector3f size, Vector3f pivot, Vector3f rotation, boolean mirror) {
        if (mirrorGeometry) {
            // [x0, x1] → [-x1, -x0]
            origin.set(-(origin.x() + size.x()), origin.y(), origin.z());
            if (pivot != null) {
                pivot.set(-pivot.x(), pivot.y(), pivot.z());
            }
            // JSON → .bbmodel 的反变换（自逆），详见方法 Javadoc
            rotation.set(-rotation.x(), -rotation.y(), rotation.z());
        }
    }

    // =========================================================
    // 动画
    // =========================================================

    /**
     * 转换动画旋转关键帧的分量，当前实现返回 {@code (-rx, -ry, rz)}。
     *
     * <p><b>已知不一致，未实测</b>：这个形状与 {@link #applyBone} 的镜像
     * 共轭 {@code (x, -y, -z)} 不同，与 {@link #applyAnimationPosition} 的
     * X 镜像也不同源。纯 Y 旋转下两者输出相同（都是 {@code -ry}），
     * 必须用含 X/Z 轴骨骼旋转的动画资产对照 Blockbench 预览才能判定
     * 哪边正确。验证之前不要"顺手统一"任何一边——旧版的补丁互相抵消
     * 就是这么来的。
     */
    public Vector3f applyAnimationRotation(float rx, float ry, float rz) {
        if (!mirrorAnimation) return new Vector3f(rx, ry, rz);
        return new Vector3f(-rx, -ry, rz);
    }

    /**
     * 转换动画位移关键帧的分量：X 镜像 {@code (-px, py, pz)}，跟随几何
     * 的镜像语义。
     *
     * <p>位移与旋转本应同源，否则"骨骼绕不过去的轴"和"骨骼移动的方向"
     * 会互相矛盾；<b>旋转通道当前未遵循同一语义</b>，见
     * {@link #applyAnimationRotation}。
     */
    public Vector3f applyAnimationPosition(float px, float py, float pz) {
        if (!mirrorAnimation) return new Vector3f(px, py, pz);
        return new Vector3f(-px, py, pz);
    }
}