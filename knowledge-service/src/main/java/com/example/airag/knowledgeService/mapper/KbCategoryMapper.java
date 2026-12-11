package com.example.airag.knowledgeService.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.airag.knowledgeService.entity.KbCategory;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface KbCategoryMapper extends BaseMapper<KbCategory> {

    @Select("SELECT COUNT(*) FROM \"knowledgeService_categories\" WHERE lower(name) = lower(#{name})")
    int countByName(String name);

    @Select("SELECT COUNT(*) FROM \"knowledgeService_categories\" WHERE lower(name) = lower(#{name}) AND id <> #{id}")
    int countByNameExclude(String name, String id);

    @Update("UPDATE \"knowledgeService_categories\" SET name = #{name} WHERE id = #{id}")
    int rename(String id, String name);

    @Select("SELECT COUNT(*) FROM \"knowledgeService_doc_categories\" WHERE category_id = #{categoryId}")
    int countDocs(String categoryId);

    @Delete("DELETE FROM \"knowledgeService_doc_categories\" WHERE category_id = #{categoryId}")
    int deleteDocs(String categoryId);
}
