package com.ykys.dicomparser.mapper;

import com.ykys.dicomparser.entity.Series;
import org.apache.ibatis.annotations.Mapper;

/**
 * @author zzx
 * @date 2024/10/18 10:03
 */
@Mapper
public interface SeriesMapper {
    Boolean save(Series series);
}
