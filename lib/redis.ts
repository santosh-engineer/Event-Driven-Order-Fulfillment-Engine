import { Redis } from '@upstash/redis';

/**
 * Optional Upstash HTTP Redis client (reads UPSTASH_REDIS_REST_URL and
 * UPSTASH_REDIS_REST_TOKEN from the environment).
 *
 * Note: The Java Spring Boot fulfillment engine connects directly to the same
 * database over TLS using REDIS_URL (rediss://...) via Lettuce.
 */
export const redis = Redis.fromEnv();
