-- Look up page ARGV[2] of a session for caller ARGV[1]; slides the TTL (ARGV[3] ms) on success.
-- KEYS[1] = sess:{sid}, KEYS[2] = seen:{sid}.
-- Returns one of:
--   {'EXPIRED'}                    session missing (expired, never existed, or Redis data lost)
--   {'FORBIDDEN'}                  session belongs to another user (TTL not touched)
--   {'COMMITTED', page JSON}       page already committed: a retry, return it unchanged
--   {'NEXT', seen id, seen id...}  page is the next one to generate; the seen set for dedup
--   {'OUT_OF_RANGE'}               page is beyond the next one: never issued by the server
local owner = redis.call('HGET', KEYS[1], 'owner')
if not owner then
  return {'EXPIRED'}
end
if owner ~= ARGV[1] then
  return {'FORBIDDEN'}
end
redis.call('PEXPIRE', KEYS[1], ARGV[3])
redis.call('PEXPIRE', KEYS[2], ARGV[3])
local page = redis.call('HGET', KEYS[1], 'page:' .. ARGV[2])
if page then
  return {'COMMITTED', page}
end
if tonumber(ARGV[2]) ~= tonumber(redis.call('HGET', KEYS[1], 'pages')) + 1 then
  return {'OUT_OF_RANGE'}
end
local reply = {'NEXT'}
for _, id in ipairs(redis.call('SMEMBERS', KEYS[2])) do
  reply[#reply + 1] = id
end
return reply
