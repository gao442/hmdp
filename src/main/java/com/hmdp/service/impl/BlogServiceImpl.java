package com.hmdp.service.impl;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.dto.Result;
import com.hmdp.dto.ScrollResult;
import com.hmdp.dto.UserDTO;
import com.hmdp.entity.Blog;
import com.hmdp.entity.Follow;
import com.hmdp.entity.User;
import com.hmdp.mapper.BlogMapper;
import com.hmdp.service.IBlogService;
import com.hmdp.service.IFollowService;
import com.hmdp.service.IUserService;
import com.hmdp.utils.RedisConstants;
import com.hmdp.utils.SystemConstants;
import com.hmdp.utils.UserHolder;
import jakarta.annotation.Resource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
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
    private static final String BLOG_LIKE_PREFIX = "blog:like:";
    @Resource
    private IFollowService followService;


    @Override
    public Result queryHotBlog(Integer current) {
        // 根据用户查询
        Page<Blog> page = this.query()
                .orderByDesc("liked")
                .page(new Page<>(current, SystemConstants.MAX_PAGE_SIZE));
        // 获取当前页数据
        List<Blog> records = page.getRecords();
        // 批量填充作者信息与当前用户点赞状态（消除 N+1 SQL）
        enrichBlogs(records);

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
        if (currentUser == null) {
            return Result.fail("用户未登录");
        }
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

    @Override
    public Result saveBlog(Blog blog) {
        if (blog == null){
            return Result.fail("笔记不存在");
        }
        // 获取登录用户
        UserDTO user = UserHolder.getUser();
        if (user == null){
            return Result.fail("用户未登录");
        }
        Long followUserId = user.getId();
        blog.setUserId(followUserId);
        // 保存探店博文
        boolean flag = save(blog);
        if (!flag){
            return Result.fail("新增笔记失败");
        }
        //获取笔记id
        Long blogId = blog.getId();
        //查询关注当前用户的人
        List<Follow> follows = followService.lambdaQuery()
                .eq(Follow::getFollowUserId, followUserId)
                .list();
        if (follows == null || follows.isEmpty()) {
            return Result.ok(blogId);
        }

        long now = System.currentTimeMillis();
        for (Follow follow : follows) {
            Long userId = follow.getUserId();
            stringRedisTemplate.opsForZSet()
                    .add(RedisConstants.FEED_KEY + userId, String.valueOf(blogId), now);
        }

        // 返回id
        return Result.ok(blogId);
    }

    @Override
    public Result queryBlogOfFollow(Long max, Integer offset) {
        UserDTO user = UserHolder.getUser();
        if (user == null){
            return Result.fail("用户未登录");
        }
        Long userId = user.getId();
        String key = RedisConstants.FEED_KEY+userId;
        Set<ZSetOperations.TypedTuple<String>> typedTuples = stringRedisTemplate
                .opsForZSet()
                .reverseRangeByScoreWithScores(key, 0, max, offset, 5);
        if (typedTuples == null || typedTuples.isEmpty()){
            return Result.ok();
        }
        List<Long> blogIdList = new ArrayList<>();
        int os = 1;
        long minTime = 0;
        for (ZSetOperations.TypedTuple<String> typedTuple : typedTuples) {
            Long blogId = Long.valueOf(typedTuple.getValue());
            blogIdList.add(blogId);
            long time = typedTuple.getScore().longValue();
            if (time == minTime) {
                os++;
            } else {
                minTime = time;
                os = 1;
            }
        }
        os = (minTime == max) ? (os + offset) : os;
        String blogIdStr = StrUtil.join(",", blogIdList);
        List<Blog> blogList = this.lambdaQuery()
                .in(Blog::getId, blogIdList)
                .last("ORDER BY FIELD(id," + blogIdStr + ")")
                .list();
        // 批量填充作者信息与当前用户点赞状态（消除 N+1 SQL）
        enrichBlogs(blogList);

        return Result.ok(ScrollResult.builder()
                .list(blogList)
                .minTime(minTime)
                .offset(os)
                .build()) ;

    }

    /**
     * 批量填充笔记列表的作者信息与当前用户点赞状态，将 N+1 次用户查询合并为 1 次
     */
    private void enrichBlogs(List<Blog> blogs) {
        if (blogs == null || blogs.isEmpty()) {
            return;
        }
        Set<Long> userIds = blogs.stream()
                .map(Blog::getUserId)
                .collect(Collectors.toSet());
        Map<Long, User> userMap = userService.listByIds(userIds).stream()
                .collect(Collectors.toMap(User::getId, Function.identity(), (a, b) -> a));
        for (Blog blog : blogs) {
            User author = userMap.get(blog.getUserId());
            if (author != null) {
                blog.setName(author.getNickName());
                blog.setIcon(author.getIcon());
            }
            blog.setIsLike(queryBlogIslike(blog.getId()));
        }
    }

    private void queryBlogByUser(Blog blog) {
        Long userId = blog.getUserId();
        User user = userService.getById(userId);
        if (user == null) {
            return;
        }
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
