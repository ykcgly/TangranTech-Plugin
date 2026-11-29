package com.tangran.tangrantech.machines;

import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import io.github.thebusybiscuit.slimefun4.implementation.Slimefun;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import me.mrCookieSlime.Slimefun.Objects.SlimefunItem.abstractItems.MachineRecipe;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenu;
import org.bukkit.inventory.ItemStack;

/**
 * 机器配方（recipe_machines / template_machines / mb_machines / super_multi_block_machines 共用）。
 *
 * <p>继承 Slimefun 的 {@link MachineRecipe} 以便直接交给 {@code MachineProcessor}
 * 驱动进度条与完成回调。在原 JS/RSC 语义之上保留三个关键特性：
 * <ul>
 *   <li><b>noConsume</b>：输入项标记为 {@code noConsume: true} 时只校验不消耗（工具类模板）；</li>
 *   <li><b>damage</b>：输入项带 {@code damage} 时按耐久扣点而非整件消耗；</li>
 *   <li><b>chance / chooseOne</b>：输出项带 {@code chance}（0-100）按概率产出；
 *       {@code chooseOne: true} 时从候选中随机只产一个。</li>
 * </ul>
 */
public final class TTRecipe extends MachineRecipe {

    private static final Random RANDOM = new Random();

    private final ItemStack[] input;
    private final ItemStack[] output;
    private final boolean[] noConsume;
    private final int[] damage;
    private final int[] chance;
    /** 输入项绑定的 GUI 槽位（-1 = 不限槽位）。 */
    private final int[] inSlot;
    private final boolean chooseOne;
    /** {@code pickRandomFromOption} / {@code pRFO}：从候选中随机挑几个（0 = 该功能关闭）。 */
    private final int pickCount;

    public TTRecipe(int ticks, ItemStack[] input, ItemStack[] output, boolean[] noConsume,
                    int[] damage, int[] chance, int[] inSlot, boolean chooseOne, int pickCount) {
        super(Math.max(0, ticks), input, output);
        this.input = input;
        this.output = output;
        this.noConsume = noConsume;
        this.damage = damage;
        this.chance = chance;
        this.inSlot = inSlot;
        this.chooseOne = chooseOne;
        this.pickCount = Math.max(0, pickCount);
    }

    @Override
    public ItemStack[] getInput() { return input; }

    @Override
    public ItemStack[] getOutput() { return output; }

    /** 该输入项是否不消耗。 */
    public boolean isNoConsume(int i) {
        return noConsume != null && i >= 0 && i < noConsume.length && noConsume[i];
    }

    /** 该输入项的耐久扣点（0 = 不按耐久处理）。 */
    public int inputDamage(int i) {
        return damage != null && i >= 0 && i < damage.length ? damage[i] : 0;
    }

    /** 该输出项的产出概率（0-100，缺省 100）。 */
    public int outputChance(int i) {
        return chance != null && i >= 0 && i < chance.length ? chance[i] : 100;
    }

    /** 该输入项绑定的 GUI 槽位（-1 = 不限）。 */
    public int inSlot(int i) {
        return inSlot != null && i >= 0 && i < inSlot.length ? inSlot[i] : -1;
    }

    /** 是否「随机只产一个」。 */
    public boolean isChooseOne() { return chooseOne; }

    /** 是否启用「从候选里随机挑 N 个」（{@code pRFO}）。 */
    public boolean isPickRandom() { return pickCount > 0; }

    /** {@code pRFO} 的 N；未启用时为 0。 */
    public int pickCount() { return pickCount; }

    /**
     * 把产出推入输出槽：按 {@code chance} 掷点，未命中的格位留空；{@code chooseOne} 时只产一个。
     * 输出槽满时停止（物品不凭空消失，等玩家取走后再产）。
     */
    public void pushOutputs(BlockMenu inv, int[] outputSlots) {
        pushOutputs(inv, outputSlots, 1);
    }

    /** @param multiplier 产出倍率（模板机器用）；≤1 视为 1。 */
    public void pushOutputs(BlockMenu inv, int[] outputSlots, int multiplier) {
        int mult = Math.max(1, multiplier);
        // pRFO：先按 chance 过滤，再随机挑 N 个（互不重复）
        if (pickCount > 0) {
            pushRandomPicks(inv, outputSlots, mult);
            return;
        }
        int onlyIndex = -1;
        if (chooseOne) {
            int candidates = 0;
            for (int i = 0; i < output.length; i++) {
                ItemStack o = output[i];
                if (o == null || o.getType().isAir()) continue;
                if (RANDOM.nextInt(100) >= outputChance(i)) continue;
                candidates++;
                if (RANDOM.nextInt(candidates) == 0) onlyIndex = i;
            }
            if (onlyIndex < 0) return;
        }
        for (int i = 0; i < output.length && i < outputSlots.length; i++) {
            if (chooseOne && i != onlyIndex) continue;
            ItemStack out = output[i];
            if (out == null || out.getType().isAir()) continue;
            if (RANDOM.nextInt(100) >= outputChance(i)) continue;
            if (pushSingle(inv, outputSlots, out, mult)) break;
        }
    }

    /**
     * {@code pickRandomFromOption} / {@code pRFO}：从 output(s) 里随机挑 {@link #pickCount} 种产出。
     *
     * <p>语义：
     * <ul>
     *   <li>先给每一项掷一次 {@code chance}（未命中直接出局，与 chooseOne 一致）；</li>
     *   <li>再在<b>幸存者</b>里无放回随机抽 {@code pickCount} 个；</li>
     *   <li>幸存者不足 {@code pickCount} 时，有几个给几个（不会补空、不会报错）；</li>
     *   <li>一个都没过 chance → 本次什么都不产（输入照常消耗）。</li>
     * </ul>
     *
     * <p>与 {@code chooseOne} 互斥：解析期会告警并以 {@code pRFO} 为准。</p>
     */
    private void pushRandomPicks(BlockMenu inv, int[] outputSlots, int mult) {
        List<Integer> cand = new ArrayList<>();
        for (int i = 0; i < output.length; i++) {
            ItemStack o = output[i];
            if (o == null || o.getType().isAir()) continue;
            if (RANDOM.nextInt(100) >= outputChance(i)) continue;
            cand.add(i);
        }
        if (cand.isEmpty()) return;
        if (cand.size() > pickCount) {
            // 部分洗牌：只把前 pickCount 个随机化，免去整表 shuffle
            for (int k = 0; k < pickCount; k++) {
                Collections.swap(cand, k, k + RANDOM.nextInt(cand.size() - k));
            }
            cand = cand.subList(0, pickCount);
        }
        for (int idx : cand) {
            if (pushSingle(inv, outputSlots, output[idx], mult)) break;
        }
    }

    /**
     * 推入一项产出（chance 已由调用方掷过）。
     *
     * @return {@code true} 表示输出槽已满，调用方应停止后续产出
     */
    private boolean pushSingle(BlockMenu inv, int[] outputSlots, ItemStack out, int mult) {
        ItemStack give = out.clone();
        if (mult > 1) {
            // 倍率放大后总量可能远超单格上限：早年直接
            // setAmount(min(scaled, maxStackSize))，多出来的部分凭空蒸发
            // （模板堆叠 64 × 单个产出 4 = 256 → 只给 64，丢 192）。
            // 改为按单格上限拆成多份依次推入输出槽；放不下就停，
            // 剩下的等玩家取走后再产（物品不丢）。
            int max = Math.max(1, give.getMaxStackSize());
            long remain = (long) give.getAmount() * mult;
            boolean full = false;
            while (remain > 0) {
                give.setAmount((int) Math.min(remain, max));
                // pushItem 不回写传入堆（字节码实证：setAmount 改的是槽内物品），
                // 未推完时返回「剩余数量的新堆」，全部推完返回 null——
                // 必须用返回值计算推入量；旧代码读 give.getAmount() 恒等于 before，
                // pushed 恒 0 → 第一个输出推完即误判「槽满」→ 每次只产一个输出。
                // 快照取在调用前，兼容「运行时构建原地回写」的行为差异。
                int snapshot = give.getAmount();
                ItemStack rest = inv.pushItem(give, outputSlots);
                int pushed = (rest == null) ? snapshot : snapshot - rest.getAmount();
                if (pushed <= 0) { full = true; break; }
                remain -= pushed;
            }
            // 本产出没推完 = 输出槽已满，后续产出也不再尝试（与原语义一致）
            return full || remain > 0;
        }
        // 同上：用返回值判断是否一件都没推入（推满返回 null）
        int snapshot = give.getAmount();
        ItemStack rest = inv.pushItem(give, outputSlots);
        return rest != null && rest.getAmount() >= snapshot;
    }

    /** 读取物品上的粘液 id（无则 null）。 */
    public static String sfIdOf(ItemStack it) {
        if (it == null || !it.hasItemMeta()) return null;
        try {
            return Slimefun.getItemDataService().getItemData(it.getItemMeta()).orElse(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 该 id 是否已注册且未被禁用。 */
    public static boolean isAvailable(String id) {
        if (id == null) return false;
        SlimefunItem sf = SlimefunItem.getById(id);
        return sf != null && !sf.isDisabled();
    }

    /** 配方的任一输入或输出引用了未注册/已禁用的粘液物品时返回 true。 */
    public boolean referencesDisabledItem() {
        for (int i = 0; i < input.length; i++) {
            String id = sfIdOf(input[i]);
            if (id != null && !isAvailable(id)) return true;
        }
        for (ItemStack out : output) {
            String id = sfIdOf(out);
            if (id != null && !isAvailable(id)) return true;
        }
        return false;
    }
}
