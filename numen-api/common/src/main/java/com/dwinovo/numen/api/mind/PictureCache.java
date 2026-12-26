package com.dwinovo.numen.api.mind;

import com.dwinovo.numen.api.agent.llm.Pictures;
import com.dwinovo.numen.api.agent.provider.Picture;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 一只大脑手边的图:内存里按编号存,发请求前 {@link Pictures#get} 按编号取。同一个编号永远是同一份字节,所以先放进来的算数;
 * 上下文边界、队列丢弃/清空或释放大脑时按引用回收({@link #retain}、{@link #clear}),在途请求用 {@link #snapshot} 拿不可变浅快照。
 */
public final class PictureCache implements Pictures {

    private final Map<String, Picture> byId = new ConcurrentHashMap<>();

    /** 放进一张图;编号为空或图为空时忽略,这个编号已经有就保留原来的那份。 */
    public void put(String id, Picture picture) {
        if (id == null || id.isBlank() || picture == null) {
            return;
        }
        byId.putIfAbsent(id, picture);
    }

    @Override
    public Picture get(String id) {
        return id == null ? null : byId.get(id);
    }

    /** 只保留编号在 {@code keep} 中的图,返回实际移除的数量。 */
    public int retain(Set<String> keep) {
        Set<String> retained = keep == null ? Set.of() : keep;
        int removed = 0;
        for (String id : byId.keySet()) {
            if (!retained.contains(id) && byId.remove(id) != null) {
                removed++;
            }
        }
        return removed;
    }

    /** 清空全部缓存。 */
    public void clear() {
        byId.clear();
    }

    /** 返回不可变浅快照(只拷引用不拷像素字节),后续 {@link #put}、{@link #retain}、{@link #clear} 不影响已取出的快照。 */
    public Pictures snapshot() {
        Map<String, Picture> copy = Map.copyOf(byId);
        return id -> id == null ? null : copy.get(id);
    }

    /** 当前缓存的图数量。 */
    public int size() {
        return byId.size();
    }

    /** 当前保留条目的字节总数(按实际保留的 {@link Picture#data()} 求和)。 */
    public long totalBytes() {
        long total = 0L;
        for (Picture picture : byId.values()) {
            byte[] data = picture.data();
            if (data != null) {
                total += data.length;
            }
        }
        return total;
    }
}
