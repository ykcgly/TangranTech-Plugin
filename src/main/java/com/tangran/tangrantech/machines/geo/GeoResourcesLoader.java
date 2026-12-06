package com.tangran.tangrantech.machines.geo;

import com.tangran.tangrantech.TT;
import com.tangran.tangrantech.load.Yaml;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.bukkit.configuration.file.YamlConfiguration;

/**
 * 加载 {@code geo_resources.yml}（RSC geo_resources 格式）→ 进程内只读资源池。
 *
 * <p>加载失败不抛异常：解析不了的条目逐条跳过，最坏情况资源池为空
 * （探测器会提示「没有配置任何 GEO 资源」）。</p>
 */
public final class GeoResourcesLoader {

    /** 内容文件名。 */
    public static final String FILE = "geo_resources.yml";

    /** 资源 id（大写） → 定义。保持 yml 顺序（展示顺序稳定）。 */
    private static final Map<String, GeoResource> RESOURCES = new LinkedHashMap<>();

    private GeoResourcesLoader() {}

    public static void load() {
        RESOURCES.clear();

        YamlConfiguration y = Yaml.loadResource(TT.plugin, FILE);
        if (y.getKeys(false).isEmpty()) {
            TT.log("geo_resources.yml 缺失或为空，GEO 资源池为空（地形探测器将无法使用）");
            return;
        }

        List<GeoResource> list = GeoResource.parseAll(y);
        int minerable = 0;
        for (GeoResource r : list) {
            RESOURCES.put(r.id(), r);
            if (r.obtainFromGeoMiner()) minerable++;
        }

        TT.plugin.getLogger().info("geo_resources.yml: 注册 " + RESOURCES.size()
                + " 种 GEO 资源（其中可开采 " + minerable + " 种）");
    }

    /** 全部资源（yml 顺序，不可修改）。 */
    public static List<GeoResource> all() {
        return List.copyOf(RESOURCES.values());
    }

    /** 全部「可被开采」的资源（{@code obtain_from_geo_miner != false}）。 */
    public static List<GeoResource> minerable() {
        List<GeoResource> out = new ArrayList<>();
        for (GeoResource r : RESOURCES.values()) {
            if (r.obtainFromGeoMiner()) out.add(r);
        }
        return out;
    }

    /** 按 id 取；没有返回 null。 */
    public static GeoResource get(String id) {
        if (id == null) return null;
        return RESOURCES.get(id.toUpperCase(Locale.ROOT));
    }

    public static boolean isEmpty() {
        return RESOURCES.isEmpty();
    }

    /** 只读视图（诊断用）。 */
    public static Map<String, GeoResource> view() {
        return Collections.unmodifiableMap(RESOURCES);
    }
}
