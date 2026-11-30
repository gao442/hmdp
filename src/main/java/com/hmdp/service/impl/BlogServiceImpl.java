package com.hmdp.service.impl;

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

import java.util.List;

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

        Boolean blogIsLike = stringRedisTemplate.opsForSet().isMember(BLOG_LIKE_PREFIX+id, String.valueOf(userId));

        if (blogIsLike == null){
            return Result.fail("笔记不存在");
        }

        if (blogIsLike){
            boolean flag = this.update()
                    .setSql("liked = liked - 1")
                    .eq("id", id)
                    .update();
            if (flag){
                stringRedisTemplate.opsForSet().
                        remove(BLOG_LIKE_PREFIX+id,String.valueOf(userId));
            }
        }else {
            boolean flag = this.update()
                    .setSql("liked = liked + 1")
                    .eq("id", id)
                    .update();
            if (flag){
                stringRedisTemplate.opsForSet().
                        add(BLOG_LIKE_PREFIX+id,String.valueOf(userId));
            }
        }
        return Result.ok();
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
        Boolean blogIsLike = stringRedisTemplate.
                opsForSet().
                isMember(BLOG_LIKE_PREFIX+id, String.valueOf(userId));

        if (blogIsLike == null){
            return false;
        }

        return blogIsLike;
    }

}
