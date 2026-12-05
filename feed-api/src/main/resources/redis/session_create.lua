-- Create a feed session with its first page, atomically (design doc §4.5 / §5.1 step 7).
-- KEYS[1] = sess:{sid} (hash), KEYS[2] = seen:{sid} (set); the {sid} hash tag keeps both in one slot.
-- ARGV[1] = owner user id, ARGV[2] = page-1 JSON, ARGV[3] = TTL ms, ARGV[4..] = video ids of page 1.
-- Returns {'CREATED'} or {'COLLISION'} (session id already in use; never expected with 128-bit ids).
if redis.call('EXISTS', KEYS[1]) == 1 then
  return {'COLLISION'}
end
redis.call('DEL', KEYS[2])
redis.call('HSET', KEYS[1], 'owner', ARGV[1], 'pages', '1', 'page:1', ARGV[2])
for i = 4, #ARGV do
  redis.call('SADD', KEYS[2], ARGV[i])
end
redis.call('PEXPIRE', KEYS[1], ARGV[3])
redis.call('PEXPIRE', KEYS[2], ARGV[3])
return {'CREATED'}
