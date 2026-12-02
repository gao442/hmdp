package com.hmdp.service.impl;

import cn.hutool.core.bean.BeanUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.dto.Result;
import com.hmdp.dto.UserDTO;
import com.hmdp.entity.Follow;
import com.hmdp.mapper.FollowMapper;
import com.hmdp.service.IFollowService;
import com.hmdp.service.IUserService;
import com.hmdp.utils.UserHolder;
import jakarta.annotation.Resource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * <p>
 *  服务实现类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Service
public class FollowServiceImpl extends ServiceImpl<FollowMapper, Follow> implements IFollowService {

    @Resource
    private StringRedisTemplate stringRedisTemplate;
    @Resource
    private IUserService userService;

    private static final String FOLLOW_KEY_PREFIX = "follow_user_id:";
    @Override
    public Result follow(Long followUserId, Boolean isFollow) {
        UserDTO currentUser = UserHolder.getUser();
        if (currentUser == null) {
            return Result.fail("用户未登录");
        }
        Long userId = currentUser.getId();
        if (userId.equals(followUserId)) {
            return Result.fail("不能关注自己");
        }
        if (Boolean.TRUE.equals(isFollow)){
            Follow follow = new Follow();
            follow.setUserId(userId);
            follow.setFollowUserId(followUserId);

            boolean flag = this.save(follow);
            if (flag){
                stringRedisTemplate.opsForSet()
                        .add(FOLLOW_KEY_PREFIX + userId, String.valueOf(followUserId));
            }
        }else {
            // 写法 A：LambdaQueryWrapper（推荐，编译期检查字段名）
            boolean flag = this.remove(new LambdaQueryWrapper<Follow>()
                    .eq(Follow::getUserId, userId)
                    .eq(Follow::getFollowUserId, followUserId));

            if (flag){
                stringRedisTemplate.opsForSet().remove(FOLLOW_KEY_PREFIX + userId, String.valueOf(followUserId));
            }
        }
        return Result.ok();
    }

    @Override
    public Result isFollow(Long followUserId) {
        UserDTO user = UserHolder.getUser();
        if (user == null) {
            return Result.ok(false);
        }
        Long userId = user.getId();
        Long count = this.lambdaQuery()
                .eq(Follow::getUserId, userId)
                .eq(Follow::getFollowUserId, followUserId)
                .count();

        return Result.ok(count != null && count > 0);
    }

    @Override
    public Result followCommons(Long userId) {

        if (userId == null){
            return Result.fail("用户id不存在");
        }
        UserDTO u = UserHolder.getUser();
        if (u == null){
            return Result.fail("用户未登录");
        }
        Long currentUserId = u.getId();

        Set<String> intersect = stringRedisTemplate.opsForSet().intersect(FOLLOW_KEY_PREFIX + userId, FOLLOW_KEY_PREFIX + currentUserId);
        if (intersect == null || intersect.isEmpty()) {
            return Result.ok(Collections.emptyList());
        }
        List<Long> idList = intersect.stream().map(Long::valueOf).toList();
        List<UserDTO> userDTOS = userService.listByIds(idList)
                .stream()
                .map(user -> {
                    return BeanUtil.copyProperties(user, UserDTO.class);
                })
                .toList();
        return Result.ok(userDTOS);
    }
}
