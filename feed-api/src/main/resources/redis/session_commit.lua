-- Commit page ARGV[2] only if it is not committed yet: the page and its seen ids are written together
-- (design doc §5.1 steps 7-8). Concurrent generators of the same page race here; exactly one wins.
-- KEYS[1] = sess:{sid}, KEYS[2] = seen:{sid}.
-- ARGV[1] = owner, ARGV[2] = page number, ARGV[3] = page JSON, ARGV[4] = TTL ms, ARGV[5..] = video ids.
-- Returns {'COMMITTED', ARGV[3]}, {'EXISTS', winner's page JSON}, {'EXPIRED'}, {'FORBIDDEN'} or {'OUT_OF_RANGE'}.
local owner = redis.call('HGET', KEYS[1], 'owner')
if not owner then
  return {'EXPIRED'}
end
if owner ~= ARGV[1] then
  return {'FORBIDDEN'}
end
local field = 'page:' .. ARGV[2]
local existing = redis.call('HGET', KEYS[1], field)
if existing then
  return {'EXISTS', existing}
end
if tonumber(ARGV[2]) ~= tonumber(redis.call('HGET', KEYS[1], 'pages')) + 1 then
  return {'OUT_OF_RANGE'}
end
redis.call('HSET', KEYS[1], field, ARGV[3], 'pages', ARGV[2])
for i = 5, #ARGV do
  redis.call('SADD', KEYS[2], ARGV[i])
end
redis.call('PEXPIRE', KEYS[1], ARGV[4])
redis.call('PEXPIRE', KEYS[2], ARGV[4])
return {'COMMITTED', ARGV[3]}
