package com.ykys.dicomparser.mapper;

import com.ykys.dicomparser.entity.Image;
import org.apache.ibatis.annotations.Mapper;

/**
 * @author zzx
 * @date 2024/10/18 10:01
 */
@Mapper
public interface ImageMapper {
    Boolean save(Image image);
}
