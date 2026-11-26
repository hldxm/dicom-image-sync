package com.ykys.syncmonitor.collect;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 不以“目录存在”代替“目标已挂载”，防止 FUSE 脱挂后误报宿主盘余量。 */
final class FilesystemProbe {
    private FilesystemProbe() { }

    static FileStore mountedStore(String mount) throws IOException {
        Path path = Paths.get(mount).toRealPath();
        if (LinuxProc.supported() && !isMounted(path.toString(), LinuxProc.read("/proc/self/mountinfo"))) {
            throw new IOException("配置路径未确认是当前进程可见的挂载点");
        }
        return Files.getFileStore(path);
    }

    /** 挂载身份 token（供写探针写前/写后比对同一挂载实例）：mount ID + 设备号 +
     *  root + 文件系统类型 + 挂载来源。token 不同必是不同挂载实例；token 相同
     *  只是尽力确认——mount ID 卸载后可能被复用，同来源快速卸载/重挂仍可能得到
     *  相同 token（只比"此刻是否挂载"会漏掉短暂脱挂后恢复的形态，本比对收窄
     *  而非消除该窗口）。非 Linux 环境无 mountinfo，退化为 FileStore 名做尽力身份。 */
    static String mountIdentity(String mount) throws IOException {
        Path path = Paths.get(mount).toRealPath();
        if (LinuxProc.supported()) {
            String token = mountIdentityToken(path.toString(), LinuxProc.read("/proc/self/mountinfo"));
            if (token == null) {
                throw new IOException("配置路径未确认是当前进程可见的挂载点（未挂载，或同路径叠加挂载无法判定当前实例）");
            }
            return token;
        }
        return "store:" + Files.getFileStore(path).name();
    }

    static boolean isMounted(String path, String mountinfo) {
        return !matchingFields(path, mountinfo).isEmpty();
    }

    /** 纯函数身份 token（null=无此挂载点或无法判定当前实例）：挂载点字段按转义
     *  解码比对，身份字段保留原文只用于相等比较。 */
    static String mountIdentityToken(String path, String mountinfo) {
        String[] fields = topmostFields(path, mountinfo);
        return fields == null ? null
                : fields[0] + "/" + fields[2] + "/" + fields[3]
                        + "/" + fields[fields.length - 3] + "/" + fields[fields.length - 2];
    }

    /** 同路径叠加挂载（overmount）时的当前可见实例：自己的 mount ID 未被另一条
     *  同路径记录用作 parent ID 的那条——新挂载的 parent 指向被覆盖的旧挂载。
     *  mountinfo 按挂载 ID 排序输出而非父子顺序，move_mount 可把较早创建的
     *  挂载盖在较晚创建的上面，不能按行序猜。候选 0 个或多个=形态异常，
     *  返回 null 保守按校验失败处理 */
    private static String[] topmostFields(String path, String mountinfo) {
        List<String[]> matched = matchingFields(path, mountinfo);
        if (matched.isEmpty()) { return null; }
        if (matched.size() == 1) { return matched.get(0); }
        Set<Long> parentIds = new HashSet<Long>();
        for (String[] fields : matched) {
            parentIds.add(id(fields[1]));
        }
        List<String[]> candidates = new ArrayList<String[]>();
        for (String[] fields : matched) {
            if (!parentIds.contains(id(fields[0]))) { candidates.add(fields); }
        }
        return candidates.size() == 1 ? candidates.get(0) : null;
    }

    /** 全部命中挂载点的记录（separator "-" 后=文件系统类型/来源/超级选项，取倒数
     *  第 2/3 个字段即类型与来源），行形态不完整的跳过 */
    private static List<String[]> matchingFields(String path, String mountinfo) {
        List<String[]> matched = new ArrayList<String[]>();
        if (mountinfo == null) { return matched; }
        for (String line : mountinfo.split("\n")) {
            String[] fields = line.split(" ");
            int separator = -1;
            for (int i = 0; i < fields.length; i++) {
                if (fields[i].equals("-")) { separator = i; break; }
            }
            if (fields.length < 10 || separator < 0) { continue; }
            String mounted = unescape(fields[4]);
            if (path.equals(mounted)) { matched.add(fields); }
        }
        return matched;
    }

    /** mount ID/parent ID 解析（非法值返回 -1：真实挂载 ID 非负，-1 不与任何 ID 相等） */
    private static long id(String field) {
        try { return Long.parseLong(field); } catch (NumberFormatException e) { return -1L; }
    }

    private static String unescape(String field) {
        return field.replace("\\040", " ").replace("\\011", "\t")
                .replace("\\012", "\n").replace("\\134", "\\");
    }
}
