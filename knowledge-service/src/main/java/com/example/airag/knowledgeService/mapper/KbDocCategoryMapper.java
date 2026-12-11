package com.example.airag.knowledgeService.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.airag.knowledgeService.entity.KbDocCategory;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.Map;

@Mapper
public interface KbDocCategoryMapper extends BaseMapper<KbDocCategory> {

    @Delete("DELETE FROM \"knowledgeService_doc_categories\" WHERE doc_name = #{docName}")
    int deleteByDoc(String docName);

    @Select("SELECT doc_name AS docName, category_id AS categoryId FROM \"knowledgeService_doc_categories\"")
    List<KbDocCategory> selectAllAssignments();

    @Select("SELECT doc_name, category_id FROM \"knowledgeService_doc_categories\"")
    List<Map<String, Object>> selectAssignmentRows();
}
