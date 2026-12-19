package mosslib.core.bedrock.command;

import com.mojang.brigadier.CommandDispatcher;
import mosslib.core.api.CommandApi;
import mosslib.core.bedrock.BedrockCache;
import mosslib.util.Text;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 基岩模型调试命令：{@code /mossbedrock}。纯客户端，无权限要求。
 *
 * <ul>
 * <li>{@code report} —— 缓存统计 + 失败清单（纯库数据）</li>
 * <li>{@code check} —— 跑所有已注册的资产检查（库管框架，使用方注入语义）</li>
 * <li>{@code reload} —— 清缓存，下次请求时重读资源包</li>
 * </ul>
 *
 * <p><b>库不认识任何使用方领域</b>：本命令自 doctor_m 移植而来，原 {@code check}
 * 整段是 TARDIS 外观逻辑——那是使用方的血，不能长在库身上（反向依赖）。
 * 现在 {@code check} 只遍历 {@link #registerCheck} 注册进来的检查体。
 *
 * <p><b>词汇表</b>：树用 {@link CommandApi} 的 <b>S 泛型核心</b>声明——
 * {@code children}/{@code command} 对 {@code FabricClientCommandSource} 和服务端
 * {@code CommandSourceStack} 是同一套方法，这里 S 由方法引用推断。
 * 收据不走 CommandApi：sendSuccess/sendFailure 是服务端 API，客户端的
 * sendFeedback/sendError 形状不同——输出助手留在本类。
 */
public final class BedrockDebugCommand {

    private BedrockDebugCommand() {}

    /** 已注册的检查：名称 → 检查体。LinkedHashMap 保持注册顺序（输出稳定）。
     *  仅客户端 init 写入、渲染线程读取——单线程契约，不加锁。 */
    private static final Map<String, Supplier<List<Component>>> CHECKS = new LinkedHashMap<>();

    /**
     * 注册一项资产检查（使用方在客户端 init 调用）。
     *
     * @param name 检查名，显示用（如 {@code "tardis_appearance"}）
     * @param check 检查体：返回要显示的问题行，<b>空 = 通过</b>；
     * 非空行原样打印（颜色 / 缩进由使用方自带）
     */
    public static void registerCheck(String name, Supplier<List<Component>> check) {
        CHECKS.put(name, check);
    }

    public static void register() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> register(dispatcher));
    }

    private static void register(CommandDispatcher<FabricClientCommandSource> dispatcher) {
        dispatcher.register(CommandApi.children("mosslib_bedrock",
                CommandApi.command("report", context -> report(context.getSource())),
                CommandApi.command("check", context -> checkAll(context.getSource())),
                CommandApi.command("reload", context -> reload(context.getSource()))));
    }

    // =========================================================
    // report
    // =========================================================

    private static int report(FabricClientCommandSource source) {
        BedrockCache.Report report = BedrockCache.report();
        header(source, Text.tr("mosslib.command.bedrock.header").getString());
        info(source, Text.tr("mosslib.command.bedrock.geometry_count").getString(),
                String.valueOf(report.geometryCount()));
        info(source, Text.tr("mosslib.command.bedrock.animation_count").getString(),
                String.valueOf(report.animationCount()));
        if (!report.hasProblems()) {
            source.sendFeedback(Text.tr("mosslib.command.bedrock.no_problems")
                    .withStyle(ChatFormatting.GREEN));
            return 1;
        }
        if (!report.failedGeometry().isEmpty()) {
            source.sendFeedback(Text.tr("mosslib.command.bedrock.failed_geometry")
                    .withStyle(ChatFormatting.RED));
            failureList(source, report.failedGeometry());
        }
        if (!report.failedAnimation().isEmpty()) {
            source.sendFeedback(Text.tr("mosslib.command.bedrock.failed_animation")
                    .withStyle(ChatFormatting.RED));
            failureList(source, report.failedAnimation());
        }
        if (!report.issues().isEmpty()) {
            source.sendFeedback(Text.tr("mosslib.command.bedrock.issues")
                    .withStyle(ChatFormatting.YELLOW));
            for (Map.Entry<Identifier, String> e : report.issues().entrySet()) {
                source.sendFeedback(Component.literal(" " + e.getKey()).withStyle(ChatFormatting.GRAY));
                source.sendFeedback(Component.literal(" " + e.getValue()).withStyle(ChatFormatting.DARK_GRAY));
            }
        }
        return 1;
    }

    /** 灰色缩进清单（geometry / animation 失败列表共用的形状）。 */
    private static void failureList(FabricClientCommandSource source, Collection<Identifier> ids) {
        for (Identifier id : ids) {
            source.sendFeedback(Component.literal(" " + id).withStyle(ChatFormatting.GRAY));
        }
    }

    // =========================================================
    // check
    // =========================================================

    /** 遍历所有已注册检查体：绿 ✓ / 红 ✗ + 问题行，最后汇总。 */
    private static int checkAll(FabricClientCommandSource source) {
        if (CHECKS.isEmpty()) {
            source.sendFeedback(Text.tr("mosslib.command.bedrock.check_none")
                    .withStyle(ChatFormatting.YELLOW));
            return 0;
        }
        header(source, Text.tr("mosslib.command.bedrock.check_header", CHECKS.size()).getString());
        int bad = 0;
        for (Map.Entry<String, Supplier<List<Component>>> e : CHECKS.entrySet()) {
            List<Component> problems = e.getValue().get();
            if (problems.isEmpty()) {
                source.sendFeedback(Text.tr("mosslib.command.bedrock.check_ok", e.getKey())
                        .withStyle(ChatFormatting.GREEN));
                continue;
            }
            bad++;
            source.sendFeedback(Text.tr("mosslib.command.bedrock.check_failed", e.getKey())
                    .withStyle(ChatFormatting.RED));
            for (Component line : problems) {
                source.sendFeedback(line);
            }
        }
        if (bad == 0) {
            source.sendFeedback(Text.tr("mosslib.command.bedrock.all_good", CHECKS.size())
                    .withStyle(ChatFormatting.GREEN));
        } else {
            source.sendFeedback(Text.tr("mosslib.command.bedrock.some_bad", bad, CHECKS.size())
                    .withStyle(ChatFormatting.YELLOW));
        }
        return bad == 0 ? 1 : 0;
    }

    // =========================================================
    // reload
    // =========================================================

    private static int reload(FabricClientCommandSource source) {
        BedrockCache.invalidateAll();
        source.sendFeedback(Text.tr("mosslib.command.bedrock.reload")
                .withStyle(ChatFormatting.GREEN));
        return 1;
    }

    // =========================================================
    // 输出
    // =========================================================

    private static void header(FabricClientCommandSource source, String text) {
        source.sendFeedback(Component.literal("[MossLib] " + text)
                .withStyle(ChatFormatting.LIGHT_PURPLE, ChatFormatting.BOLD));
    }

    private static void info(FabricClientCommandSource source, String label, String value) {
        source.sendFeedback(Component.literal(" " + label + " ")
                .withStyle(ChatFormatting.GRAY)
                .append(Component.literal(value).withStyle(ChatFormatting.WHITE)));
    }
}