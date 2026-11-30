package com.hmdp.service.impl;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.dto.Result;
import com.hmdp.dto.UserDTO;
import com.hmdp.entity.Blog;
import com.hmdp.entity.User;
import com.hmdp.mapper.BlogMapper;
import com.hmdp.service.IBlogService;
import com.hmdp.service.IUserService;
import com.hmdp.utils.SystemConstants;
import com.hmdp.utils.UserHolder;
import jakarta.annotation.Resource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * <p>
 *  服务实现类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Service
public class BlogServiceImpl extends ServiceImpl<BlogMapper, Blog> implements IBlogService {

    @Resource
    private IUserService userService;
    @Resource
    private StringRedisTemplate stringRedisTemplate;
    private String BLOG_LIKE_PREFIX="blog:like:";


    @Override
    public Result queryHotBlog(Integer current) {
        // 根据用户查询
        Page<Blog> page = this.query()
                .orderByDesc("liked")
                .page(new Page<>(current, SystemConstants.MAX_PAGE_SIZE));
        // 获取当前页数据
        List<Blog> records = page.getRecords();
        // 查询用户
        records.forEach(blog -> {
            queryBlogByUser(blog);
            blog.setIsLike(queryBlogIslike(blog.getId()));
        });
        // 查询是否点赞

        return Result.ok(records);
    }
    @Override
    public Result queryBlog(Long id) {
        if (id == null){
            return Result.fail("笔记id不存在");
        }
        Blog blog = this.query().eq("id", id)
                .one();
        if (blog == null ){
            return Result.fail("笔记不存在");
        }
        queryBlogByUser(blog);

        blog.setIsLike(queryBlogIslike(id));

        return Result.ok(blog);
    }

    @Override
    public Result likeBlog(Long id) {
        if (id == null){
            return Result.fail("笔记id不存在");
        }
        UserDTO currentUser = UserHolder.getUser();
        Long userId = currentUser.getId();

        Double score = stringRedisTemplate.opsForZSet().score(BLOG_LIKE_PREFIX + id, String.valueOf(userId));

        if (score != null){
            boolean flag = this.update()
                    .setSql("liked = liked - 1")
                    .eq("id", id)
                    .update();
            if (flag){
                stringRedisTemplate.opsForZSet().
                        remove(BLOG_LIKE_PREFIX+id,String.valueOf(userId));
            }
        }else {
            boolean flag = this.update()
                    .setSql("liked = liked + 1")
                    .eq("id", id)
                    .update();
            if (flag){
                stringRedisTemplate.opsForZSet().
                        add(BLOG_LIKE_PREFIX+id,String.valueOf(userId),System.currentTimeMillis());
            }
        }
        return Result.ok();
    }

    @Override
    public Result likesBlog(Long id) {

        if (id == null){
            return Result.fail("笔记id不存在");
        }

        Set<String> range = stringRedisTemplate.opsForZSet().range(BLOG_LIKE_PREFIX + id, 0, 4);

        if (range == null || range.isEmpty()) {
            return Result.ok(Collections.emptyList());
        }
        // 1. 转成 Long 集合
        List<Long> ids = range.stream().map(Long::valueOf).collect(Collectors.toList());
        String idStr = StrUtil.join(",", ids);
        // 2. 用 ORDER BY FIELD(id, 5, 1) 强制按 ZSet 顺序返回，只需 1 次 SQL！
        List<UserDTO> userDTOs = userService.query()
                .in("id", ids)
                .last("ORDER BY FIELD(id," + idStr + ")")
                .list()
                .stream()
                .map(user -> BeanUtil.copyProperties(user, UserDTO.class))
                .toList();
        return Result.ok(userDTOs);
    }

    private void queryBlogByUser(Blog blog) {
        Long userId = blog.getUserId();
        User user = userService.getById(userId);
        blog.setName(user.getNickName());
        blog.setIcon(user.getIcon());
    }

    private Boolean queryBlogIslike(Long id){

        UserDTO currentUser = UserHolder.getUser();
        if (currentUser == null) {
            // 游客未登录，默认返回未点赞
            return false;
        }
        Long userId = currentUser.getId();
        Double score = stringRedisTemplate.
                opsForZSet().score(BLOG_LIKE_PREFIX + id, String.valueOf(userId));

        if (score == null){
            return false;
        }

        return true;
    }

}
