package com.ykys.dicomparser.mapper;

import com.baomidou.dynamic.datasource.annotation.DS;
import com.ykys.dicomparser.domain.model.ImageIdentity;
import com.ykys.dicomparser.domain.model.SyncJob;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import java.util.List;

@DS("360")
@Mapper
public interface ImageIdentityMapper {
    List<com.ykys.dicomparser.domain.model.VerifiedFileReplica> findVerifiedReplicas(@Param("jobId") Long jobId);

    ImageIdentity find(@Param("hospital") String hospital, @Param("key") String key);
    /** 该院是否已建立过逻辑身份（存在性探针，uk 前缀命中即返回） */
    int existsForHospital(@Param("hospital") String hospital);
    List<ImageIdentity> findFinalPath(@Param("path") String path);
    List<ImageIdentity> findSeries(@Param("hospital") String hospital, @Param("series") String series);
    List<ImageIdentity> findStudyFile(@Param("hospital") String hospital, @Param("study") String study,
                                       @Param("path") String path);
    int reserve(ImageIdentity identity);
    int markPublished(@Param("id") Long id);
    int recordReuseBytes(@Param("jobId") Long jobId, @Param("path") String path,
                        @Param("hospital") String hospital);
    SyncJob findStudyOwner(@Param("hospital") String hospital, @Param("study") String study);
    /** 与该 Study 建立关联的全部目录（已绑主目录＋已 link 的兄弟目录）——共享目录归因用 */
    List<SyncJob> findStudyDirectories(@Param("hospital") String hospital, @Param("study") String study);
    int linkStudy(@Param("jobId") Long jobId, @Param("token") String token,
                  @Param("canonicalId") Long canonicalId, @Param("study") String study);
    int markReplica(@Param("jobId") Long jobId, @Param("path") String path,
                    @Param("identity") ImageIdentity identity, @Param("reused") boolean reused,
                    @Param("sourceSize") long sourceSize,
                    @Param("sourceMtime") java.time.LocalDateTime sourceMtime);
}
