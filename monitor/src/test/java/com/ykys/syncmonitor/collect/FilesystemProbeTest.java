package com.ykys.syncmonitor.collect;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** mountinfo 挂载判定解析（纯字符串、跨平台可跑）：写探针与容量探测共用的
 *  "不以目录存在代替已挂载"防线在此单测，写探针行为测试用 spy 解耦挂载判定 */
class FilesystemProbeTest {

    @Test
    void mountinfoLineMatchesExactMountPoint() {
        String mountinfo = ""
                + "26 0 0:21 / / rw,relatime - ext4 /dev/sda1 rw\n"
                + "39 26 0:21 /tmp /home/xxxSoftware/mount rw,relatime - fuse.seaweedfs weed:nfs rw\n";
        assertTrue(FilesystemProbe.isMounted("/home/xxxSoftware/mount", mountinfo));
        assertTrue(FilesystemProbe.isMounted("/", mountinfo));
        assertFalse(FilesystemProbe.isMounted("/home/xxxSoftware", mountinfo), "挂载点父目录不算已挂载");
        assertFalse(FilesystemProbe.isMounted("/home/xxxSoftware/mount/sub", mountinfo), "挂载点子目录不算挂载点本体");
        assertFalse(FilesystemProbe.isMounted("/home/xxxSoftware/mount", null), "mountinfo 不可读=不确认");
    }

    @Test
    void escapedSpaceInMountPointIsDecoded() {
        String mountinfo = "39 26 0:21 / /mnt/my\\040share rw - fuse.seaweedfs weed:nfs rw\n";
        assertTrue(FilesystemProbe.isMounted("/mnt/my share", mountinfo), "空格转义 \\040 须还原后比对");
    }

    @Test
    void malformedLinesAreSkippedNotFatal() {
        String mountinfo = "garbage line\n\nshort\n39 26 0:21 / /data rw,relatime - ext4 /dev/sdb1 rw\n";
        assertTrue(FilesystemProbe.isMounted("/data", mountinfo));
        assertFalse(FilesystemProbe.isMounted("/garbage", mountinfo));
    }

    @Test
    void mountIdentityTokenCarriesInstanceFieldsAndNullsWhenAbsent() {
        String mountinfo = "39 26 0:21 / /home/xxxSoftware/mount rw,relatime - fuse.seaweedfs weed:nfs rw\n";
        assertEquals("39/0:21///fuse.seaweedfs/weed:nfs",
                FilesystemProbe.mountIdentityToken("/home/xxxSoftware/mount", mountinfo),
                "token = mount ID/设备/root/文件系统类型/来源");
        assertNull(FilesystemProbe.mountIdentityToken("/data", mountinfo), "未挂载路径无身份");
        assertNull(FilesystemProbe.mountIdentityToken("/data", null), "mountinfo 不可读无身份");
    }

    @Test
    void changedMountIdOrBindRootChangesIdentityToken() {
        String before = "39 26 0:21 / /home/xxxSoftware/mount rw - fuse.seaweedfs weed:nfs rw\n";
        String remounted = "77 26 0:21 / /home/xxxSoftware/mount rw - fuse.seaweedfs weed:nfs rw\n";
        String bindMount = "80 26 0:21 /sub /home/xxxSoftware/mount rw - fuse.seaweedfs weed:nfs rw\n";
        String original = FilesystemProbe.mountIdentityToken("/home/xxxSoftware/mount", before);
        assertNotEquals(original,
                FilesystemProbe.mountIdentityToken("/home/xxxSoftware/mount", remounted),
                "重挂获得新的 mount ID 时须视为不同挂载实例（mount ID 卸载后可能复用，"
                        + "token 相同不证明中间未发生重挂——README 尽力识别口径）");
        assertNotEquals(original,
                FilesystemProbe.mountIdentityToken("/home/xxxSoftware/mount", bindMount),
                "同设备不同 root 的 bind mount 也是不同挂载实例");
    }

    @Test
    void stackedOvermountIdentityUsesTopmostRecord() {
        // 后挂的 77 覆盖 39（77 的 parent 指向 39）：可见实例是 77，取被遮蔽的
        // 旧记录会把叠加前后的身份都读成旧 token，身份变化漏报
        String mountinfo = ""
                + "39 26 0:21 / /home/xxxSoftware/mount rw - fuse.seaweedfs weed:nfs rw\n"
                + "77 39 0:22 / /home/xxxSoftware/mount rw - fuse.seaweedfs weed:nfs rw\n";
        assertEquals("77/0:22///fuse.seaweedfs/weed:nfs",
                FilesystemProbe.mountIdentityToken("/home/xxxSoftware/mount", mountinfo),
                "同路径叠加挂载须取未被别的记录用作 parent 的那条");
    }

    @Test
    void movedOlderMountOnTopIsChosenRegardlessOfRecordOrder() {
        // move_mount 可把较早创建的挂载盖在较晚创建的上面：top-most 的 mount ID
        // 更小、记录在前——mountinfo 按挂载 ID 排序≠父子顺序，按行序取会选中
        // 被遮蔽的下层，必须按 parent 关系判
        String mountinfo = ""
                + "10 20 0:22 / /home/xxxSoftware/mount rw - fuse.seaweedfs weed:new rw\n"
                + "20 26 0:21 / /home/xxxSoftware/mount rw - fuse.seaweedfs weed:old rw\n";
        assertEquals("10/0:22///fuse.seaweedfs/weed:new",
                FilesystemProbe.mountIdentityToken("/home/xxxSoftware/mount", mountinfo),
                "top-most 判定须与记录顺序无关");
    }

    @Test
    void ambiguousStackedRecordsFailClosedInsteadOfGuessing() {
        // 两条同路径记录互不构成父子（形态异常）：判不出当前实例就返回 null 走
        // 校验失败，不按行序猜；"是否挂载"判定不受影响
        String mountinfo = ""
                + "10 26 0:22 / /home/xxxSoftware/mount rw - fuse.seaweedfs weed:a rw\n"
                + "20 26 0:21 / /home/xxxSoftware/mount rw - fuse.seaweedfs weed:b rw\n";
        assertNull(FilesystemProbe.mountIdentityToken("/home/xxxSoftware/mount", mountinfo),
                "候选不唯一时不得按行序挑一条");
        assertTrue(FilesystemProbe.isMounted("/home/xxxSoftware/mount", mountinfo));
    }
}
