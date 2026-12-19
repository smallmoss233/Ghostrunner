package mosslib.core.bedrock;

import net.minecraft.resources.Identifier;
import org.joml.Vector3f;

import java.util.List;
import java.util.Map;

/**
 * 基岩版几何模型——已转换到 Minecraft 坐标系的纯数据。
 *
 * <p>所有轴向与镜像处理已在 {@link BedrockParser} 中通过 {@link BedrockAxes}
 * 一次性完成。本类只承载转换结果：自身不做任何轴向处理，渲染器同样不做。
 *
 * <p><b>不变性是约定，不是类型保证</b>：组件均为 record（字段引用不可变），
 * 但 {@link Vector3f} 是可变对象，解析阶段会就地改写 pivot / rotation / origin
 * （见 {@link BedrockAxes#applyBone} / {@link BedrockAxes#applyCube}）。
 * 解析结束后，任何代码都不应再修改本模型的字段；遍历一律只读。
 *
 * @param texture 贴图资源标识
 * @param textureWidth 贴图宽度（像素），UV 归一化用
 * @param textureHeight 贴图高度（像素），UV 归一化用
 * @param rootBones 骨骼森林的根，渲染与包围盒遍历的入口：天然无父的骨骼，
 *   加上环检测时被剪断父链、提升为根的骨骼（见 {@link BedrockParser}）
 * @param byName 全部骨骼按名称的索引，供动画绑定等按名查找
 */
public record BedrockGeometryModel(
        Identifier texture,
        int textureWidth,
        int textureHeight,
        List<Bone> rootBones,
        Map<String, Bone> byName
) {

    /**
     * 骨骼。
     *
     * <p>{@code pivot} / {@code rotation} 均为 {@link BedrockAxes#applyBone}
     * 转换后的值（pivot 已 X 镜像，rotation 为 X 镜像共轭 {@code (x, -y, -z)}），
     * 下游直接使用，不要再翻转。
     *
     * <p>{@code children} 在解析阶段是可变列表（用于连接父子关系），解析完成后
     * 只读遍历。{@code parentName} 保留供诊断与环检测使用。
     *
     * @param name 骨骼名
     * @param parentName 父骨骼名；无父骨骼时为 {@code null}
     * @param pivot 骨骼 pivot（已转换）
     * @param rotation 骨骼旋转，欧拉角（度），已转换
     * @param cubes 挂载在该骨骼上的 cube
     * @param children 子骨骼
     */
    public record Bone(
            String name,
            String parentName,
            Vector3f pivot,
            Vector3f rotation,
            List<Cube> cubes,
            List<Bone> children
    ) {}

    /**
     * 立方体。
     *
     * @param origin 角点（骨骼本地坐标，已转换）。<b>不保证是最小角</b>：
     *   它是否为最小角只取决于 {@code size} 的符号——size 为正时是最小角
     *   （X 镜像后依然是），size 为负时是最大角（镜像与否皆然）。
     *   渲染前按各轴 min/max 归一
     * @param size 尺寸。解析器不强制为正：单轴可为 0（平面片，见
     *   {@link #hasVolume()}）；为负时 origin 落在最大角一侧，见上
     * @param pivot 旋转中心（已转换）；{@code null} 表示跟随骨骼 pivot
     * @param rotation 欧拉角（度）。已含 {@link BedrockAxes#applyCube} 的
     *   导出反变换 {@code (-x, -y, z)}（即 Blockbench 内部值），组合旋转时
     *   必须使用 {@link BedrockRenderMath#cubeRotationEuler} 的配套定序——
     *   两者缺一不可，少任何一边姿态都是错的
     * @param faceUvs 每个面的贴图矩形，键为 north/south/east/west/up/down
     * @param mirror Blockbench 的 mirror 标记：仅翻转 U，<b>不影响顶点位置</b>
     *   （几何镜像由 {@link BedrockAxes} 完成，与本字段无关）
     * @param uvRotation 贴图在该面内旋转的角度（0/90/180/270），来自 cube 的 uv_rotation
     */
    public record Cube(
            Vector3f origin,
            Vector3f size,
            Vector3f pivot,
            Vector3f rotation,
            Map<String, FaceUv> faceUvs,
            boolean mirror,
            int uvRotation
    ) {

        /** 兼容构造器：uvRotation 为 0。 */
        public Cube(Vector3f origin, Vector3f size, Vector3f pivot, Vector3f rotation, Map<String, FaceUv> faceUvs, boolean mirror) {
            this(origin, size, pivot, rotation, faceUvs, mirror, 0);
        }

        /** 三轴尺寸都非零即视为有体积的立方体；任一轴为 0（平面片）返回 false。 */
        public boolean hasVolume() {
            return size.x() != 0f && size.y() != 0f && size.z() != 0f;
        }
    }

    /**
     * 每个面在贴图上的矩形区域，单位：像素。
     *
     * <p>负 {@code uv_size} 已在解析时折算为 {@link #flipU} / {@link #flipV}，
     * 所以 {@code w} / {@code h} 恒为正。
     *
     * @param u 矩形起点 u（像素）
     * @param v 矩形起点 v（像素）
     * @param w 矩形宽（像素，恒为正）
     * @param h 矩形高（像素，恒为正）
     * @param flipU U 轴翻转
     * @param flipV V 轴翻转
     * @param uvRotation 贴图在该面内旋转的角度（0/90/180/270）
     */
    public record FaceUv(float u, float v, float w, float h, boolean flipU, boolean flipV, int uvRotation) {

        /** 兼容构造器：uvRotation 为 0。 */
        public FaceUv(float u, float v, float w, float h, boolean flipU, boolean flipV) {
            this(u, v, w, h, flipU, flipV, 0);
        }
    }
}