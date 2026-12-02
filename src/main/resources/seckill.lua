local voucherId = ARGV[1]
local userId = ARGV[2]
local orderId = ARGV[3]

local stockKey = 'seckill:stock:' .. voucherId
local orderKey = 'seckill:order:' .. voucherId

-- 1. 判断库存是否充足（key 不存在时 tonumber(false) 为 nil，需判空防止比较报错）
local stock = tonumber(redis.call('get', stockKey))
if (not stock or stock <= 0) then
    return 1
end
-- 2. 判断用户是否下过单
if (redis.call('sismember', orderKey, userId) == 1) then
    return 2
end
-- 3. 扣库存、保存用户并投递消息到 Stream 队列
redis.call('incrby', stockKey, -1)
redis.call('sadd', orderKey, userId)
redis.call('xadd', 'stream.orders', '*', 'userId', userId, 'voucherId', voucherId, 'id', orderId)
return 0