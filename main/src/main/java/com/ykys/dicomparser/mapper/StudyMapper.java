package com.ykys.dicomparser.mapper;

import com.ykys.dicomparser.entity.Study;
import org.apache.ibatis.annotations.Mapper;

/**
 * @author zzx
 * @date 2024/10/18 10:04
 */
@Mapper
public interface StudyMapper {
    Study getById(Integer id);

    Boolean save(Study study);
}
