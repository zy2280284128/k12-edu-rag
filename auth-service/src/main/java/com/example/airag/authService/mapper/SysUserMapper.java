package com.example.airag.authService.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.airag.authService.entity.SysUser;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface SysUserMapper extends BaseMapper<SysUser> {
}