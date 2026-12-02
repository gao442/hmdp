package com.hmdp.service.impl;

import cn.hutool.core.bean.BeanUtil;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.dto.Result;
import com.hmdp.dto.UserDTO;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.mapper.VoucherOrderMapper;
import com.hmdp.service.ISeckillVoucherService;
import com.hmdp.service.IVoucherOrderService;
import com.hmdp.utils.RedisIdWorker;
import com.hmdp.utils.UserHolder;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Resource;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.context.ApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.stream.*;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * <p>
 *  服务实现类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Service
/*
所有贴了 @Service 的类默认都是单例（Singleton）
 */
public class VoucherOrderServiceImpl extends ServiceImpl<VoucherOrderMapper, VoucherOrder> implements IVoucherOrderService {

    @Resource
    private ISeckillVoucherService seckillVoucherService;
    @Resource
    private RedisIdWorker redisIdWorker;
    @Resource
    private StringRedisTemplate stringRedisTemplate;
    @Resource
    private RedissonClient redissonClient;
    @Resource
    private ApplicationContext applicationContext;

    private static final String QUEUE_NAME = "stream.orders";
    private static final String GROUP_NAME = "g1";
    private static final String CONSUMER_NAME = "c1";

    private static final DefaultRedisScript<Long> SECKILL_SCRIPT;

    private volatile IVoucherOrderService proxy;
    private volatile boolean running = true;

    static {
        SECKILL_SCRIPT = new DefaultRedisScript<>();
        SECKILL_SCRIPT.setLocation(new ClassPathResource("seckill.lua"));
        SECKILL_SCRIPT.setResultType(Long.class);
    }

    //private BlockingQueue<VoucherOrder> orderBlockingQueue = new ArrayBlockingQueue<>(1024*1024);

    //生产环境不推荐直接用 Executors.newSingleThreadExecutor()
    //如果业务不断往里提交大量耗时任务，任务会无限堆积在无界队列里，最终引发 OOM（内存溢出）；
    // 生产中推荐直接手动 new ThreadPoolExecutor(...) 并指定有界队列和拒绝策略
    private static final ExecutorService SECKILL_ORDER_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "seckill-order-consumer");
        thread.setDaemon(true);
        return thread;
    });




    @PostConstruct
    private void init(){
        SECKILL_ORDER_EXECUTOR.submit(new VoucherOrderHandler());
    }

    /**
     * 容器销毁前优雅停止异步消费线程，避免停机期间继续连接 Redis 报错
     */
    @PreDestroy
    public void destroy() {
        running = false;
        SECKILL_ORDER_EXECUTOR.shutdownNow();
    }

    /**
     * 幂等创建 Stream 与消费者组（若已存在 BUSYGROUP 则直接跳过）
     */
    private void initStreamGroup() {
        try {
            stringRedisTemplate.execute((RedisCallback<Void>) connection -> {
                connection.streamCommands().xGroupCreate(
                        QUEUE_NAME.getBytes(StandardCharsets.UTF_8),
                        GROUP_NAME,
                        ReadOffset.from("0"),
                        true
                );
                return null;
            });
        } catch (Exception e) {
            if (!isBusyGroupException(e)) {
                log.warn("初始化秒杀 Stream 消费组异常: " + e.getMessage());
            }
        }
    }

    private boolean isBusyGroupException(Throwable throwable) {
        Throwable cur = throwable;
        while (cur != null) {
            if (cur.getMessage() != null && cur.getMessage().contains("BUSYGROUP")) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    /**
     * 延迟获取自身 Spring AOP 代理对象，避免应用重启直接消费 Stream 时 proxy 为空
     */
    private IVoucherOrderService getProxy() {
        if (proxy == null) {
            proxy = applicationContext.getBean(IVoucherOrderService.class);
        }
        return proxy;
    }

//    private class VoucherOrderHandler implements Runnable{
//        @Override
//        public void run() {
//            while (true){
//                //获取阻塞队列第一个元素，如果没有则一直等待直到元素出现
//                try {
//                    VoucherOrder voucherOrder = orderBlockingQueue.take();
//
//                    handleVoucherOrder(voucherOrder);
//                } catch (Exception e) {
//                    log.error("处理订单异常信息",e);
//                }
//            }
//        }
//    }
private class VoucherOrderHandler implements Runnable {
    @Override
    public void run() {
        initStreamGroup();
        while (running && !Thread.currentThread().isInterrupted()) {
            //获取阻塞队列第一个元素，如果没有则一直等待直到元素出现
            try {

                List<MapRecord<String, Object, Object>> records = stringRedisTemplate.opsForStream().read(
                        Consumer.from(GROUP_NAME, CONSUMER_NAME),
                        StreamReadOptions.empty().count(1).block(Duration.ofSeconds(2)),
                        StreamOffset.create(QUEUE_NAME, ReadOffset.lastConsumed())
                );

                //判断是否拿到了数据
                if (records == null || records.isEmpty()) {
                    continue;
                }
                //拿到后进行数据封装
                MapRecord<String, Object, Object> record = records.get(0);
                Map<Object, Object> map = record.getValue();
                RecordId recordId = record.getId();
                //写入数据库
                VoucherOrder voucherOrder = BeanUtil.fillBeanWithMap(map, new VoucherOrder(), true);
                handleVoucherOrder(voucherOrder);

                //进行xack确认
                stringRedisTemplate.opsForStream().acknowledge(
                        QUEUE_NAME,
                        GROUP_NAME,
                        recordId
                );

            } catch (Exception e) {
                if (!running || Thread.currentThread().isInterrupted()) {
                    break;
                }
                log.error("处理订单异常信息", e);
                handlePendingList();
            }

        }
    }

    private void handlePendingList() {
        while (running && !Thread.currentThread().isInterrupted()) {
            //获取阻塞队列第一个元素，如果没有则一直等待直到元素出现
            try {

                List<MapRecord<String, Object, Object>> records = stringRedisTemplate.opsForStream().read(
                        Consumer.from(GROUP_NAME, CONSUMER_NAME),
                        StreamReadOptions.empty().count(1),
                        StreamOffset.create(QUEUE_NAME, ReadOffset.from("0"))
                );

                //判断是否拿到了数据
                if (records == null || records.isEmpty()) {
                    break;
                }
                //拿到后进行数据封装
                MapRecord<String, Object, Object> record = records.get(0);
                Map<Object, Object> map = record.getValue();
                RecordId recordId = record.getId();
                //写入数据库
                VoucherOrder voucherOrder = BeanUtil.fillBeanWithMap(map, new VoucherOrder(), true);
                handleVoucherOrder(voucherOrder);

                //进行ack确认
                stringRedisTemplate.opsForStream().acknowledge(
                        QUEUE_NAME,
                        GROUP_NAME,
                        recordId
                );

            } catch (Exception e) {
                if (!running || Thread.currentThread().isInterrupted()) {
                    break;
                }
                log.error("处理pendingList异常信息", e);
                try {
                    Thread.sleep(20);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }
}


    private void handleVoucherOrder(VoucherOrder voucherOrder) {
        Long userId = voucherOrder.getUserId();

        RLock lock = redissonClient.getLock("lock:order:" + userId);

        boolean flag = lock.tryLock();
        if (!flag) {
            return;
        }

        try {
            getProxy().createVoucherOrderRedis(voucherOrder);
        } finally {
            lock.unlock();
        }

    }


    @Override
    public Result seckillVoucher(Long voucherId) {
//        Long userId = UserHolder.getUser().getId();
//
//        Long flag = stringRedisTemplate.execute(
//                SECKILL_SCRIPT,
//                Collections.emptyList(),
//                voucherId.toString(), userId.toString());
//
//        int ret = flag.intValue();
//        if (ret != 0){
//            if (ret == 1){
//                return Result.fail("库存不足");
//            }else {
//                return Result.fail("重复下单");
//            }
//        }
//        Long orderId = redisIdWorker.nextId("order");
//
//        VoucherOrder voucherOrder = VoucherOrder.builder()
//                .id(orderId)
//                .voucherId(voucherId)
//                .userId(userId)
//                .build();
//
//        proxy = (IVoucherOrderService) AopContext.currentProxy();
//        //放进jvm阻塞队列
//        orderBlockingQueue.add(voucherOrder);
//
//        return Result.ok(orderId);
        UserDTO currentUser = UserHolder.getUser();
        if (currentUser == null) {
            return Result.fail("用户未登录");
        }
        Long userId = currentUser.getId();
        Long orderId = redisIdWorker.nextId("order");

        Long flag = stringRedisTemplate.execute(
                SECKILL_SCRIPT,
                Collections.emptyList(),
                voucherId.toString(), userId.toString(), String.valueOf(orderId));
        if (flag == null) {
            return Result.fail("秒杀执行异常");
        }

        int ret = flag.intValue();
        if (ret != 0) {
            if (ret == 1) {
                return Result.fail("库存不足");
            } else {
                return Result.fail("重复下单");
            }
        }




        return Result.ok(orderId);

    }


//    @Override
//    public Result seckillVoucher(Long voucherId) {
//        if (voucherId == null){
//            return Result.fail("订单id不存在");
//        }
//        SeckillVoucher voucher = seckillVoucherService.getById(voucherId);
//        if (voucher == null){
//            return Result.fail("活动不存在");
//        }
//        if (LocalDateTime.now().isAfter(voucher.getEndTime())){
//            return Result.fail("活动已经结束");
//        }
//        if (LocalDateTime.now().isBefore(voucher.getBeginTime())){
//            return Result.fail("活动还没开始");
//        }
//        Integer stock = voucher.getStock();
//        if (stock<1){
//            return Result.fail("库存不足");
//        }
//        Long userId = UserHolder.getUser().getId();
//        /*
//        1. 先加锁 → 2. 开启事务 → 3. 查单 + 扣库存 + 插订单 →
//        4. 提交事务（真正写进 MySQL） → 5. 最后才释放锁
//
//        必须得先加上锁再去开启事务提交事务，最后在解开锁
//         */
//
//        /*
//        代码里双引号写死的 "xxx" → 自动在常量池
//
//        但是
//        底层是现场 new String(...)；
//        new String("1010")：显式 new 出来的
//        带变量的字符串拼接
//        这三种不在字符串常量池，因此每次去字符串常量池取出来的字符串都是不同的地址
//        .intern() 的唯一作用：就是把外面动态生成的字符串，强行送进字符串常量池去比对
//        池子里有了就直接拿池子里唯一的那一份，保证拿到的地址是一样的
//         */
//        /*
//        this是指serviceimp的实例化对象
//        全局只有一个serviceimp的实例化对象
//
//        写 this 或 .class：括号里的东西永远不变（全网只有 1 个），
//        所以把所有不同用户全锁在了一起
//         */
//        /*
//        利用jvm内部的锁监视器实现锁机制
//         */

    /// /        synchronized (userId.toString().intern()) {
    /// /            //代理为什么是这个类型的对象
    /// /            /*
    /// /            Spring 造出来的这个代理对象 都一定会实现你的 IVoucherOrderService 接口
    /// /            兄弟不能强转成兄弟，只能转成共同的接口 IVoucherOrderService‘
    /// /
    /// /              所以自己内部直接 this 调自己时，相当于绕开了外面的动态代理对象
    /// /
    /// /             */
    /// /            IVoucherOrderService proxy = (IVoucherOrderService) AopContext.currentProxy();
    /// /            return proxy.createVoucherOrder(voucherId);
    /// /        }
//        /*
//        proxy是外面的壳，获取proxy是为了从里面"跳出去"，再从壳的入口进来
//
//         */
//        //SimpleRedisLock lock = new SimpleRedisLock("voucherOrder"+userId,stringRedisTemplate);
//        RLock lock = redissonClient.getLock("voucherOrder:" + userId);
//
//        boolean flag = lock.tryLock();
//        if (!flag){
//            return Result.fail("每个人只能下单一次");
//            //拿不到锁就直接返回失败（非阻塞）
//        }
//        try {
//            IVoucherOrderService proxy = (IVoucherOrderService) AopContext.currentProxy();
//            return proxy.createVoucherOrder(voucherId);
//        } finally {
//            lock.unlock();
//        }
//    }
    @Transactional
    public Result createVoucherOrder(Long voucherId) {

        Long userId = UserHolder.getUser().getId();

        Long count = this.query()
                .eq("user_id", userId)
                .eq("voucher_id", voucherId)
                .count();
        if (count > 0) {
            return Result.fail("每个人只能抢一单");
        }

        boolean success = seckillVoucherService.update()
                //mysql会强行加锁，保证一致性
                .setSql("stock = stock - 1")
                .eq("voucher_id", voucherId)
                .gt("stock", 0)
                .update();
        if (!success) {
            return Result.fail("库存不足");
        }

        VoucherOrder voucherOrder = new VoucherOrder();
        Long voucherOrderId = redisIdWorker.nextId("voucherOrder");
        voucherOrder.setId(voucherOrderId);
        voucherOrder.setVoucherId(voucherId);
        voucherOrder.setUserId(userId);
        this.save(voucherOrder);

        return Result.ok(voucherOrderId);
    }

    @Override
    @Transactional
    public void createVoucherOrderRedis(VoucherOrder voucherOrder) {
        Long userId = voucherOrder.getUserId();

        Long count = this.query()
                .eq("user_id", userId)
                .eq("voucher_id", voucherOrder.getVoucherId())
                .count();
        if (count > 0) {
            return;
        }

        boolean success = seckillVoucherService.update()
                //mysql会强行加锁，保证一致性
                .setSql("stock = stock - 1")
                .eq("voucher_id", voucherOrder.getVoucherId())
                .gt("stock", 0)
                .update();
        if (!success) {
            return;
        }

        this.save(voucherOrder);
    }
}
/*
“单机下用 synchronized 锁用户 ID 常量池配合 Spring 代理事务能解决一人一单，
但集群多 JVM 下会失效，所以需要基于 Redis 的分布式锁。
 最早我们用 SET NX EX 加锁防死锁，为了防业务超时误删别人的锁，
 在 value 里存了 UUID + 线程ID，
 并用 Lua 脚本把判断和删除做成原子操作。
 不过手写锁还有不可重入、不能重试、无法自动续期和主从丢锁四个问题
 ，所以生产中直接换了 Redisson：它用 Hash + Lua 实现可重入
 ，用 Pub/Sub + Semaphore 实现低开销的阻塞重试，
 在不指定 leaseTime 时靠 WatchDog 看门狗每 10 秒递归续期回 30 秒
 ，极端强一致场景还可以用 MultiLock 联锁在多台独立节点上全员加锁，
 并配合数据库唯一索引做最终兜底。
 */
