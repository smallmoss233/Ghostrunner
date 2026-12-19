package mosslib.core.api;

import mosslib.MossLib;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntityType;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * 注册表自动填充：字段声明 + 一次性扫描注册。
 *
 * <p>约定：注册类的 {@code public static final} 字段在类初始化时经本类工厂创建
 * （工厂负责 26.3 要求的 setId 并记录 id），随后在 mod init 调用对应入口完成真正的注册。
 *
 * <p><b>线程与时机契约</b>：全部方法仅限 mod 初始化线程调用；同一 (类, 注册表)
 * 组合至多注册一次——重复调用会抛 {@link IllegalStateException}。原生 Registry
 * 对重复 id 是<b>静默替换</b>，比崩溃难查得多，所以拦截必须发生在这一层。
 *
 * <p><b>postRegister 钩子</b>：注册类可声明 {@code static void postRegister()}，
 * 在该类第一次经<b>任意入口</b>完成注册后触发，每类至多一次。
 * 历史教训：旧版钩子只从 items() 接线，走其他入口的类写了钩子静默不跑。
 * <b>时序注意</b>：一个类经多个入口注册时（如 blocksWithItems + sounds），
 * 钩子在第一个入口完成时触发，此时后续注册表尚未注册——钩子若依赖
 * "所有字段都已注册"，请只在最后调用的那个入口对应的类里写钩子，或自查。
 *
 * <p><b>泛型核心</b>：{@link #of} / {@link #create} / {@link #registerAll}
 * 适用于任意 vanilla 注册表；items/blocks/... 只是薄壳。新增类型两行接入：
 * <pre>{@code
 * public static void particles(Class<?> clazz) {
 *     registerAll(clazz, BuiltInRegistries.PARTICLE_TYPE, ParticleType.class);
 * }
 * }</pre>
 */
public final class AutoRegister {

    private AutoRegister() {}

    // ==================== 注解 ====================

    /** 标记在 Block 字段上：注册 Block 但不自动创建 BlockItem。 */
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.FIELD)
    public @interface NoItem {}

    // ==================== ID 追踪 ====================

    /** object -> Identifier，扫描时反查 id。
     * <b>必须强引用</b>：对象在工厂返回到字段赋值之间只被这张表持有——
     * 换成弱引用会让 GC 在这个窗口期回收它。别"优化"成 WeakHashMap。
     * 不清理也不是泄漏：注册对象本来就被注册表终身持有，表不构成增量。 */
    private static final Map<Object, Identifier> ID_BY_OBJECT = new IdentityHashMap<>();

    /** (类, 注册表) 已注册标记：拦重复调用。 */
    private static final Map<Class<?>, Set<Registry<?>>> REGISTERED = new IdentityHashMap<>();

    /** postRegister 已触发的类：一个类经多个入口注册时，钩子只跑一次。 */
    private static final Set<Class<?>> POST_REGISTER_DONE = Collections.newSetFromMap(new IdentityHashMap<>());

    // ==================== 泛型核心（任意注册表类型） ====================

    /** 登记一个<b>已构造</b>对象的注册 id，供扫描注册时反查。
     *  适用于任何不需要预 setId 的类型（调用方自证 build 用的 key 与
     *  这里的 modId/id 一致——预构建变体的固有约定）。 */
    public static <T> T of(String modId, String id, T value) {
        ID_BY_OBJECT.put(value, Identifier.fromNamespaceAndPath(modId, id));
        return value;
    }

    /** 记录 + 工厂构造。适合不需要预 setId 的类型（工厂只收 id），如 SoundEvent。 */
    public static <T> T create(String modId, String id, Function<Identifier, T> factory) {
        Identifier ident = Identifier.fromNamespaceAndPath(modId, id);
        T value = factory.apply(ident);
        ID_BY_OBJECT.put(value, ident);
        return value;
    }

    /** 泛型注册入口：注册类里所有 {@code public static final T} 字段到任意注册表。
     *  raw Registry 是泛型擦除边界（vanilla 注册表与字段类型无法在编译期对齐
     *  EntityType<?> 这类通配），收口在这一个方法里。 */
    @SuppressWarnings({"rawtypes", "unchecked"})
    public static <T> void registerAll(Class<?> clazz, Registry registry, Class<T> type) {
        markRegistered(clazz, registry);
        List<String> problems = new ArrayList<>();
        int count = 0;
        for (Field field : clazz.getDeclaredFields()) {
            if (!isValid(field, type)) continue;
            T instance = getStaticField(field, type, problems);
            if (instance == null) continue; // 问题已记录，聚合后统一失败
            Identifier id = ID_BY_OBJECT.get(instance);
            if (id == null) {
                problems.add(field.getName() + " was not created via AutoRegister factory");
                continue;
            }
            Registry.register(registry, id, instance);
            MossLib.LOGGER.debug("[AutoRegister] Registered {} -> {}", id, clazz.getSimpleName());
            count++;
        }
        failIfProblems(clazz, problems);
        MossLib.LOGGER.info("[AutoRegister] {} {} from {}",
                count, registry.key().identifier(), clazz.getSimpleName());
        tryInvokePostRegister(clazz);
    }

    // ==================== 工厂（26.3 必须在构造前 setId 的类型） ====================

    /**
     * 创建一个带注册 id 的 Item。
     * <p>26.3 起 {@link Item.Properties} 必须在构造前通过 {@code setId} 声明注册键，
     * 否则会抛 {@code NullPointerException: Item id not set}。
     *
     * @param factory 接收已经带 id 的 {@link Item.Properties}，返回具体 Item 实例
     */
    public static Item item(String modId, String id, Function<Item.Properties, Item> factory) {
        Identifier ident = Identifier.fromNamespaceAndPath(modId, id);
        Item item = factory.apply(new Item.Properties().setId(ResourceKey.create(Registries.ITEM, ident)));
        ID_BY_OBJECT.put(item, ident);
        return item;
    }

    /** 创建一个带注册 id 的 Block（同 {@link #item} 的 setId 时机要求）。 */
    public static Block block(String modId, String id, Function<Block.Properties, Block> factory) {
        Identifier ident = Identifier.fromNamespaceAndPath(modId, id);
        Block block = factory.apply(Block.Properties.of().setId(ResourceKey.create(Registries.BLOCK, ident)));
        ID_BY_OBJECT.put(block, ident);
        return block;
    }

    /**
     * 构建并登记一个 {@link EntityType}（推荐）。
     * <p>工厂拿到的 key 保证与登记 id 一致——预构建版 {@link #entity(String, String, EntityType)}
     * 里 id 要写两遍，写岔了是静默 desync。
     */
    public static <T extends EntityType<?>> T entity(String modId, String id,
                                                     Function<ResourceKey<EntityType<?>>, T> factory) {
        return of(modId, id, factory.apply(ResourceKey.create(Registries.ENTITY_TYPE,
                Identifier.fromNamespaceAndPath(modId, id))));
    }

    /** 为已构造的 {@link EntityType} 登记 id（{@link #of} 的类型薄壳）。 */
    public static <T extends EntityType<?>> T entity(String modId, String id, T type) {
        return of(modId, id, type);
    }

    /** 构建并登记一个 {@link BlockEntityType}（推荐，同 {@link #entity(String, String, Function)} 的理由）。 */
    public static <T extends BlockEntityType<?>> T blockEntity(String modId, String id,
                                                               Function<ResourceKey<BlockEntityType<?>>, T> factory) {
        return of(modId, id, factory.apply(ResourceKey.create(Registries.BLOCK_ENTITY_TYPE,
                Identifier.fromNamespaceAndPath(modId, id))));
    }

    /** 为已构造的 {@link BlockEntityType} 登记 id（{@link #of} 的类型薄壳）。 */
    public static <T extends BlockEntityType<?>> T blockEntity(String modId, String id, T type) {
        return of(modId, id, type);
    }

    /** 创建一个带注册 id 的 SoundEvent（variable-range，适合绝大多数音效）。
     *  SoundEvent 是正牌 vanilla 注册表（BuiltInRegistries.SOUND_EVENT），
     *  不需要预 setId，走 {@link #create} 即可。 */
    public static SoundEvent sound(String modId, String id) {
        return create(modId, id, SoundEvent::createVariableRangeEvent);
    }

    // ==================== 公开注册入口（全部是 registerAll 的薄壳） ====================

    /** 注册类里所有 public static final Item 字段。 */
    public static void items(Class<?> clazz) {
        registerAll(clazz, BuiltInRegistries.ITEM, Item.class);
    }

    /** 注册类里所有 public static final Block 字段。 */
    public static void blocks(Class<?> clazz) {
        registerAll(clazz, BuiltInRegistries.BLOCK, Block.class);
    }

    /** 注册所有 EntityType 字段。 */
    public static void entities(Class<?> clazz) {
        registerAll(clazz, BuiltInRegistries.ENTITY_TYPE, EntityType.class);
    }

    /** 注册所有 BlockEntityType 字段。 */
    public static void blockEntities(Class<?> clazz) {
        registerAll(clazz, BuiltInRegistries.BLOCK_ENTITY_TYPE, BlockEntityType.class);
    }

    /** 注册类里所有 public static final SoundEvent 字段。 */
    public static void sounds(Class<?> clazz) {
        registerAll(clazz, BuiltInRegistries.SOUND_EVENT, SoundEvent.class);
    }

    /**
     * 注册所有 Block，并为每个 Block 创建一个带同样 id 的 BlockItem。
     * <p>被 {@link NoItem} 注解标记的字段会跳过 BlockItem 创建。
     */
    public static void blocksWithItems(Class<?> clazz) {
        markRegistered(clazz, BuiltInRegistries.BLOCK);
        List<String> problems = new ArrayList<>();
        int blocks = 0;
        int items = 0;
        for (Field field : clazz.getDeclaredFields()) {
            if (!isValid(field, Block.class)) continue;
            Block block = getStaticField(field, Block.class, problems);
            if (block == null) continue;
            Identifier blockId = ID_BY_OBJECT.get(block);
            if (blockId == null) {
                problems.add(field.getName() + " was not created via AutoRegister.block()");
                continue;
            }
            Registry.register(BuiltInRegistries.BLOCK, blockId, block);
            blocks++;
            if (!field.isAnnotationPresent(NoItem.class)) {
                ResourceKey<Item> itemKey = ResourceKey.create(Registries.ITEM, blockId);
                BlockItem blockItem = new BlockItem(block, new Item.Properties().setId(itemKey));
                Registry.register(BuiltInRegistries.ITEM, blockId, blockItem);
                items++;
            }
        }
        failIfProblems(clazz, problems);
        MossLib.LOGGER.info("[AutoRegister] {} blocks + {} items from {}", blocks, items, clazz.getSimpleName());
        tryInvokePostRegister(clazz);
    }

    // ==================== 私有工具 ====================

    /** 聚合所有问题一次性失败：单字段出错通常意味着 init 顺序整体不对，
     *  逐个 continue 只会把"少注册"拖到运行期才暴露，且只报得出第一个错。 */
    private static void failIfProblems(Class<?> clazz, List<String> problems) {
        if (problems.isEmpty()) return;
        IllegalStateException e = new IllegalStateException("[AutoRegister] " + clazz.getName()
                + " 有 " + problems.size() + " 个字段未能注册:\n  - " + String.join("\n  - ", problems));
        MossLib.LOGGER.error("[AutoRegister] registration failed for {}", clazz.getName(), e);
        throw e;
    }

    /** 同一 (类, 注册表) 第二次注册 = 静默替换已注册对象，必须在这里炸响。 */
    private static void markRegistered(Class<?> clazz, Registry<?> registry) {
        Set<Registry<?>> set = REGISTERED.computeIfAbsent(clazz, c -> Collections.newSetFromMap(new IdentityHashMap<>()));
        if (!set.add(registry)) {
            throw new IllegalStateException("[AutoRegister] " + clazz.getName()
                    + " already registered to this registry — duplicate init call?");
        }
    }

    /** 读静态字段；null / 不可访问记入 problems（不再各自抛异常吞掉后续字段的问题）。 */
    private static <T> T getStaticField(Field field, Class<T> type, List<String> problems) {
        try {
            Object value = field.get(null);
            if (value == null) {
                problems.add(field.getName() + " is null — AutoRegister 必须在字段初始化之后调用");
                return null;
            }
            return type.cast(value);
        } catch (IllegalAccessException e) {
            problems.add(field.getName() + " 不可访问: " + e);
            return null;
        }
    }

    /** 每个类至多触发一次，无论经几个入口注册。钩子可选，名字约定 {@code postRegister}。 */
    private static void tryInvokePostRegister(Class<?> clazz) {
        if (!POST_REGISTER_DONE.add(clazz)) return;
        Method method;
        try {
            method = clazz.getDeclaredMethod("postRegister");
        } catch (NoSuchMethodException e) {
            return; // 钩子可选：没写就没事
        }
        if (!Modifier.isStatic(method.getModifiers())) {
            MossLib.LOGGER.error("[AutoRegister] postRegister() must be static in {}", clazz.getName());
            throw new IllegalStateException("postRegister() must be static in " + clazz.getName());
        }
        try {
            method.setAccessible(true);
            method.invoke(null);
            MossLib.LOGGER.debug("[AutoRegister] Invoked postRegister() on {}", clazz.getSimpleName());
        } catch (InvocationTargetException e) {
            // 解包：让钩子里抛的真实异常直接浮上来，栈帧指向出错的业务代码
            Throwable cause = e.getCause();
            MossLib.LOGGER.error("[AutoRegister] postRegister() failed on {}", clazz.getName(), cause);
            throw cause instanceof RuntimeException re ? re : new RuntimeException(cause);
        } catch (ReflectiveOperationException e) {
            MossLib.LOGGER.error("[AutoRegister] Failed to invoke postRegister() on {}", clazz.getName(), e);
            throw new RuntimeException(e);
        }
    }

    private static boolean isValid(Field field, Class<?> expectedType) {
        int mod = field.getModifiers();
        return Modifier.isPublic(mod) && Modifier.isStatic(mod) && Modifier.isFinal(mod)
                && expectedType.isAssignableFrom(field.getType());
    }
}