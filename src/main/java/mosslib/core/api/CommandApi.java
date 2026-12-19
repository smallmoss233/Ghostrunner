package mosslib.core.api;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import org.jetbrains.annotations.Nullable;

import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 命令树构建词汇表——构建期形状工具 + 服务端回执快捷方式。
 *
 * <p><b>S 泛型核心</b>：全部形状 API（children/command/dual/byId/flagPair、
 * Sub 流式拼装、xyz 链、id 节点、CommandTarget 寻址语义、suggestions）对
 * Brigadier 的 source 类型 S 中立——服务端 {@code CommandSourceStack} 与
 * Fabric 客户端 {@code FabricClientCommandSource} 共用同一套词汇，S 由
 * 目标类型 / 方法引用 / lambda 体推断分流。节点工厂直接用 Brigadier 自带的
 * {@link LiteralArgumentBuilder} 与 {@link RequiredArgumentBuilder#argument}，
 * 不经 Commands / ClientCommands 特化——这正是泛化可行的原因。
 *
 * <p><b>形状与语义分离</b>：本类只提供结构（裸命令找附近、id 参数显式寻址、
 * x y z [dim] 链、on/off 成对子命令），「附近是什么、id 怎么解析、建议什么」
 * 由使用方的 {@link CommandTarget} 注入。库不持任何使用方翻译键——失败消息由
 * 使用方的 resolver 自己发。
 *
 * <p><b>三层 API，按形状规整度选用</b>：
 * <ol>
 *   <li>组合子 {@link #command}/{@link #dual}/{@link #byId}/{@link #flagPair}：
 *       一行一个子命令；</li>
 *   <li>{@link #children}：把容器节点压平成一列兄弟，缩进即层级，
 *       漏接兄弟节点在视觉上直接暴露（转录丢命令的事故模式）；</li>
 *   <li>{@link Sub}：异形子命令（xyz 变体、参数链 + 寻址）的流式拼装，
 *       带 target 上下文，不必退回裸 Brigadier。</li>
 * </ol>
 *
 * <p><b>服务端特化</b>：回执（{@link #success}/{@link #fail}）与玩家拦截
 * （{@link #requirePlayer}）依赖 {@code CommandSourceStack} 独有的 API
 * （sendSuccess/sendFailure、ServerPlayer），固定在服务端类型上；客户端命令的
 * 输出形状不同（sendFeedback/sendError），用使用方本地小助手。
 *
 * <p>刻意<b>不走</b>注解扫描（命令版 AutoRegister）：命令树是异构结构，
 * 注解化等于用字符串重新发明 Brigadier，还丢掉编译期检查。词汇表方案
 * 漏接线直接编译错误，这正是要的性质。参数节点本身（类型、取值范围、校验）
 * 继续用原生 Brigadier——词汇表只接管「寻址结构」。
 */
public final class CommandApi {

    private CommandApi() {}

    // ==================== 泛型核心：执行器语义 ====================

    /** 拿到目标之后要做的事。ctx 全能访问——业务可以读任意参数（如 tier）。 */
    @FunctionalInterface
    public interface TargetExecutor<S, T> {
        int run(CommandContext<S> ctx, T target) throws CommandSyntaxException;
    }

    /** 布尔旗标执行器：on/open、off/close 成对子命令共用一个动作。 */
    @FunctionalInterface
    public interface FlagExecutor<S, T> {
        int run(S source, T target, boolean on) throws CommandSyntaxException;
    }

    /**
     * 一种目标的寻址语义。使用方按 source 类型各声明一两个实例。
     *
     * <p><b>契约</b>：resolve 返回 null = 失败，库静默返回 0——
     * 需要失败消息的话，resolver 在返回 null 前自己发。
     * 附近分支若要求玩家，用 {@code getPlayerOrException()}（控制台 → 异常）。
     */
    public record CommandTarget<S, T>(
            @Nullable SuggestionProvider<S> idSuggestions,
            Nearby<S, T> nearby,
            ById<S, T> byId
    ) {
        @FunctionalInterface
        public interface Nearby<S, T> {
            @Nullable T resolve(S source) throws CommandSyntaxException;
        }

        @FunctionalInterface
        public interface ById<S, T> {
            @Nullable T resolve(S source, String id) throws CommandSyntaxException;
        }

        public static <S, T> CommandTarget<S, T> of(@Nullable SuggestionProvider<S> idSuggestions,
                                                    Nearby<S, T> nearby, ById<S, T> byId) {
            return new CommandTarget<>(idSuggestions, nearby, byId);
        }
    }

    // ==================== 泛型核心：执行器（原语） ====================

    /** 附近寻址执行器：解析 → 失败返 0 → 成功跑 action。 */
    public static <S, T> Command<S> nearbyExecutor(CommandTarget<S, T> target, TargetExecutor<S, T> action) {
        return ctx -> {
            T t = target.nearby().resolve(ctx.getSource());
            return t == null ? 0 : action.run(ctx, t);
        };
    }

    /** 显式寻址执行器：读 {@code id} 参数解析。 */
    public static <S, T> Command<S> byIdExecutor(CommandTarget<S, T> target, TargetExecutor<S, T> action) {
        return ctx -> {
            T t = target.byId().resolve(ctx.getSource(), StringArgumentType.getString(ctx, "id"));
            return t == null ? 0 : action.run(ctx, t);
        };
    }

    // ==================== 泛型核心：零件（原语） ====================

    /** id 参数 + 补全，不带 executes——异形命令的拼装件（dest 形式二 / throttle）。 */
    public static <S, T> RequiredArgumentBuilder<S, String> idNode(CommandTarget<S, T> target) {
        RequiredArgumentBuilder<S, String> node = RequiredArgumentBuilder.argument("id", StringArgumentType.word());
        if (target.idSuggestions() != null) {
            node.suggests(target.idSuggestions());
        }
        return node;
    }

    /** id 参数 + 补全 + 显式寻址执行。 */
    public static <S, T> RequiredArgumentBuilder<S, String> idArgument(
            CommandTarget<S, T> target, TargetExecutor<S, T> action) {
        return idNode(target).executes(byIdExecutor(target, action));
    }

    /** x y z [dim] 参数链，dim 位带补全。dim 分支可省（onCoordsDim = null）。
     *  链头必须显式类型见证：argument 的 S 只在返回类型出现，接收者位置
     *  推断不到 → 落成 Object；直接赋值则可从目标类型推断（见 dim）。 */
    public static <S> RequiredArgumentBuilder<S, Double> xyz(
            Command<S> onCoords,
            @Nullable Command<S> onCoordsDim,
            @Nullable SuggestionProvider<S> dimSuggestions) {
        RequiredArgumentBuilder<S, Double> z = RequiredArgumentBuilder.<S, Double>argument(
                "z", DoubleArgumentType.doubleArg()).executes(onCoords);
        if (onCoordsDim != null) {
            // 直接赋值 = 赋值上下文，S 从目标类型推断，无需见证
            RequiredArgumentBuilder<S, String> dim = RequiredArgumentBuilder.argument(
                    "dim", StringArgumentType.word());
            if (dimSuggestions != null) dim.suggests(dimSuggestions);
            z.then(dim.executes(onCoordsDim));
        }
        return RequiredArgumentBuilder.<S, Double>argument("x", DoubleArgumentType.doubleArg())
                .then(RequiredArgumentBuilder.<S, Double>argument("y", DoubleArgumentType.doubleArg())
                        .then(z));
    }

    /** 读取 {@link #xyz} 声明的 x y z 参数并取整为方块坐标。
     *  读取器和声明器同源：参数名改动只会在这一处编译报错。 */
    public static <S> BlockPos readXyz(CommandContext<S> ctx) {
        return BlockPos.containing(
                DoubleArgumentType.getDouble(ctx, "x"),
                DoubleArgumentType.getDouble(ctx, "y"),
                DoubleArgumentType.getDouble(ctx, "z"));
    }

    // ==================== 泛型核心：组合子（一层） ====================

    /** 叶子命令：name + 直接 executes（无参数、无寻址分支）。 */
    public static <S> LiteralArgumentBuilder<S> command(String name, Command<S> action) {
        return LiteralArgumentBuilder.<S>literal(name).executes(action);
    }

    /** 容器节点压平：子命令排成一列，缩进即层级，漏接一个兄弟节点视觉上直接暴露。 */
    @SafeVarargs
    public static <S> LiteralArgumentBuilder<S> children(
            String name, LiteralArgumentBuilder<S>... children) {
        LiteralArgumentBuilder<S> node = LiteralArgumentBuilder.literal(name);
        for (LiteralArgumentBuilder<S> child : children) {
            node.then(child);
        }
        return node;
    }

    /** on/off（open/close）成对子命令，双寻址：door open/close、brake on/off 这类模式。
     *  两个子命令共享同一个 {@link FlagExecutor}，只差布尔位。 */
    public static <S, T> LiteralArgumentBuilder<S> flagPair(
            String name, String onName, String offName, CommandTarget<S, T> target, FlagExecutor<S, T> action) {
        return children(name,
                dual(onName, target, (ctx, t) -> action.run(ctx.getSource(), t, true)),
                dual(offName, target, (ctx, t) -> action.run(ctx.getSource(), t, false)));
    }

    /** 双寻址子命令：裸命令 = 附近，带 id = 显式。id 分支结构自带，漏不掉。 */
    public static <S, T> LiteralArgumentBuilder<S> dual(
            String name, CommandTarget<S, T> target, TargetExecutor<S, T> action) {
        return sub(name, target).dual(action).build();
    }

    /** 仅 id 寻址子命令（没有"附近"语义的命令，如 release）。 */
    public static <S, T> LiteralArgumentBuilder<S> byId(
            String name, CommandTarget<S, T> target, TargetExecutor<S, T> action) {
        return sub(name, target).byId(action).build();
    }

    // ==================== 泛型核心：Sub（异形子命令流式拼装，三层） ====================

    /** 流式拼装一个子命令节点：组合子覆盖不了的形状（xyz 变体、参数链）用这个，
     *  不必退回裸 Brigadier。最终 {@link Sub#build()} 收口。 */
    public static <S, T> Sub<S, T> sub(String name, CommandTarget<S, T> target) {
        return new Sub<>(name, target);
    }

    public static final class Sub<S, T> {
        private final LiteralArgumentBuilder<S> node;
        private final CommandTarget<S, T> target;
        private boolean bareSet;

        private Sub(String name, CommandTarget<S, T> target) {
            this.node = LiteralArgumentBuilder.literal(name);
            this.target = target;
        }

        /** 裸命令（附近寻址）直接执行。重复调用会被这里拦下——Brigadier 的
         *  executes 是静默覆盖，接线错误不该被吞掉。 */
        public Sub<S, T> nearby(TargetExecutor<S, T> action) {
            if (bareSet) {
                throw new IllegalStateException("'" + node.getLiteral() + "' 的裸 executes 已设置，"
                        + "重复 nearby()/dual() 会静默覆盖前一个");
            }
            node.executes(nearbyExecutor(target, action));
            bareSet = true;
            return this;
        }

        /** {@code <id>} 分支直接执行（带补全）。 */
        public Sub<S, T> byId(TargetExecutor<S, T> action) {
            node.then(idArgument(target, action));
            return this;
        }

        /** 双寻址：裸命令 + {@code <id>}，同一动作。 */
        public Sub<S, T> dual(TargetExecutor<S, T> action) {
            return nearby(action).byId(action);
        }

        /** 附近寻址 + {@code x y z} 链（无 dim 分支）。 */
        public Sub<S, T> nearbyXyz(TargetExecutor<S, T> action) {
            return nearbyXyz(action, null, null);
        }

        /** 附近寻址 + {@code x y z [dim]} 链。dim 动作/补全传 null = 无 dim 分支。 */
        public Sub<S, T> nearbyXyz(TargetExecutor<S, T> action, @Nullable TargetExecutor<S, T> dimAction,
                                   @Nullable SuggestionProvider<S> dimSuggestions) {
            node.then(xyz(nearbyExecutor(target, action),
                    dimAction == null ? null : nearbyExecutor(target, dimAction), dimSuggestions));
            return this;
        }

        /** {@code <id>} + {@code x y z} 链（无 dim 分支）。 */
        public Sub<S, T> byIdXyz(TargetExecutor<S, T> action) {
            return byIdXyz(action, null, null);
        }

        /** {@code <id> x y z [dim]} 链（id 位带补全）。 */
        public Sub<S, T> byIdXyz(TargetExecutor<S, T> action, @Nullable TargetExecutor<S, T> dimAction,
                                 @Nullable SuggestionProvider<S> dimSuggestions) {
            node.then(idNode(target).then(xyz(byIdExecutor(target, action),
                    dimAction == null ? null : byIdExecutor(target, dimAction), dimSuggestions)));
            return this;
        }

        /** 附加一个参数节点（x.y.z 之外的类型参数，如 tier）+ 双寻址：
         *  {@code name <arg>} = 附近，{@code name <arg> <id>} = 显式。
         *  传入的 arg 不要预先 executes，本方法会接管执行分支。 */
        public Sub<S, T> argDual(RequiredArgumentBuilder<S, ?> arg, TargetExecutor<S, T> action) {
            node.then(arg.executes(nearbyExecutor(target, action)).then(idArgument(target, action)));
            return this;
        }

        /** 逃逸舱：直接挂任意现成子树。 */
        public Sub<S, T> then(LiteralArgumentBuilder<S> child) {
            node.then(child);
            return this;
        }

        /** 收口：返回字面量节点。 */
        public LiteralArgumentBuilder<S> build() {
            return node;
        }
    }

    // ==================== 泛型核心：补全 / 解析 ====================

    /** 动态字符串建议：每次补全实时取候选（注册表内容会变，别预先算好存成静态）。 */
    public static <S> SuggestionProvider<S> suggestions(Function<S, ? extends Iterable<String>> supplier) {
        return (ctx, builder) -> {
            for (String s : supplier.apply(ctx.getSource())) {
                builder.suggest(s);
            }
            return builder.buildFuture();
        };
    }

    /** 宽容版 Identifier.parse：非法返回 null 而不是抛异常。 */
    public static @Nullable Identifier parseIdentifier(String input) {
        try {
            return Identifier.parse(input);
        } catch (Exception e) {
            return null;
        }
    }

    // ==================== 服务端特化（CommandSourceStack） ====================

    /** 三参目标执行器：target + 已解析好的 player（不再需要自己判 null）。 */
    @FunctionalInterface
    public interface PlayerTargetExecutor<T> {
        int run(CommandContext<CommandSourceStack> ctx, ServerPlayer player, T target)
                throws CommandSyntaxException;
    }

    /** 要求玩家的目标执行器：控制台 → 发 failure 组件并返回 0，不进 action。
     *  失败组件由使用方给（mosslib 不持使用方翻译键）。 */
    public static <T> TargetExecutor<CommandSourceStack, T> requirePlayer(
            PlayerTargetExecutor<T> action, Supplier<Component> failure) {
        return (ctx, t) -> {
            ServerPlayer player = ctx.getSource().getPlayer();
            return player == null ? fail0(ctx.getSource(), failure.get()) : action.run(ctx, player, t);
        };
    }

    /** 成功回执：sendSuccess + 返回 1，调用点直接 {@code return CommandApi.success(...)}。 */
    public static int success(CommandSourceStack source, boolean overlay, String key, Object... args) {
        source.sendSuccess(() -> Component.translatable(key, args), overlay);
        return 1;
    }

    /** 失败回执：sendFailure + 返回 0。 */
    public static int fail(CommandSourceStack source, String key, Object... args) {
        source.sendFailure(Component.translatable(key, args));
        return 0;
    }

    private static int fail0(CommandSourceStack source, Component message) {
        source.sendFailure(message);
        return 0;
    }
}