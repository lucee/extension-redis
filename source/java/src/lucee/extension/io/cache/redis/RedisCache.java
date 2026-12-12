package lucee.extension.io.cache.redis;

import java.io.IOException;
import java.net.Socket;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

import org.apache.commons.pool2.impl.BaseObjectPoolConfig;
import org.apache.commons.pool2.impl.GenericObjectPoolConfig;

import lucee.commons.io.cache.Cache;
import lucee.commons.io.cache.CacheEntry;
import lucee.commons.io.cache.CacheKeyFilter;
import lucee.commons.io.cache.exp.CacheException;
import lucee.commons.io.log.Log;
import lucee.extension.io.cache.pool.RedisFactory;
import lucee.extension.io.cache.pool.RedisPool;
import lucee.extension.io.cache.pool.RedisPoolConfig;
import lucee.extension.io.cache.pool.RedisPoolListener;
import lucee.extension.io.cache.pool.RedisPoolListenerNotifyOnReturn;
import lucee.extension.io.cache.redis.InfoParser.DebugObject;
import lucee.extension.io.cache.redis.Redis.Pipeline;
import lucee.extension.io.cache.redis.sm.SecretReciever;
import lucee.extension.io.cache.redis.sm.SecretReciever.CredDat;
import lucee.extension.io.cache.util.Coder;
import lucee.loader.engine.CFMLEngine;
import lucee.loader.engine.CFMLEngineFactory;
import lucee.loader.util.Util;
import lucee.runtime.config.Config;
import lucee.runtime.type.Struct;
import lucee.runtime.util.Cast;

public class RedisCache extends CacheSupport implements Command {

	private static long counter = Long.MIN_VALUE;

	protected final Object TOKEN = new Object();

	protected CFMLEngine engine = CFMLEngineFactory.getInstance();
	protected Cast caster = engine.getCastUtil();

	protected int socketTimeout;
	protected long liveTimeout;
	protected long idleTimeout;
	protected long connTimeout;
	protected String password;

	private ClassLoader cl;

	// config pool
	private int defaultExpire;

	private int databaseIndex;

	private RedisPool pool;

	private String host;
	private int port;
	private String socketPath;

	private String username;

	/**
	 * Optional key prefix (LDEV-4389), set from the `keyPrefix` init argument. When set, every key this cache
	 * reads or writes is stored as `<keyPrefix><key>`, and clear/keys/entries/remove(filter) only touch keys with that
	 * prefix, so several caches can share one Redis without seeing (or clearing) each other's keys.
	 * null (default) means no prefix: keys are stored as they always were.
	 */
	private String keyPrefix;
	private byte[] keyPrefixBytes;

	/**
	 * Whether the near-cache (async drain thread + local read cache) is enabled.
	 * Set from the `nearCache` init argument; defaults to true (existing behaviour).
	 * When false, every get/put round-trips Redis directly — required for multi-node
	 * deployments where the near-cache has no cross-node invalidation channel.
	 *
	 * Was previously `final true`; non-final now so init() can override. The field
	 * is effectively-final after init (written once at config time), so the JIT
	 * stable-field heuristic should still specialise the hot get/put paths.
	 */
	private boolean async = true;

	private Storage storage = new Storage(this);

	// LDEV-7151: guards release(), so the storage thread and the pool are only shut down once
	private final Object releaseLock = new Object();
	private boolean released = false;

	private Log log;

	// secret manager
	private String secretName;
	private String region;
	private String accessKeyId;
	private String secretKey;
	private boolean ssl;

	private final Object token = new Object();

	/**
	 * Near-cache write-commit delay (ms): when set, the async drain thread sleeps this many
	 * ms after each drain cycle completes (i.e. after the queue empties and the drain has
	 * been notified of the next put). Letting puts batch up reduces Redis writes under burst
	 * traffic at the cost of fresh data taking that long to reach the backing store. Also
	 * used by tests to deterministically observe near-cache state while puts pile up.
	 * Package-private — read directly by the Storage inner class, no public getter.
	 * Set via the `nearCacheWriteCommitDelay` init argument; null (default) disables it.
	 *
	 * Boxed type so we can represent the "unset" case as null.
	 */
	Integer nearCacheWriteCommitDelay = null;

	public RedisCache() {
		// storage.start() deferred to init() — async flag may be overridden by `nearCache` init arg.
	}

	@Override
	public void init(Config config, String cacheName, Struct arguments) throws IOException {
		init(config, arguments);
	}

	public void init(Struct arguments) throws IOException {
		init(null, arguments);
	}

	public void init(Config config, Struct arguments) throws IOException {
		this.cl = arguments.getClass().getClassLoader();
		if (config == null) config = CFMLEngineFactory.getInstance().getThreadConfig();

		async = caster.toBooleanValue(arguments.get("nearCache", null), true);
		if (async) storage.start();

		nearCacheWriteCommitDelay = caster.toIntValue(arguments.get("nearCacheWriteCommitDelay", null), 0);
		nearCacheWriteCommitDelay = nearCacheWriteCommitDelay <= 0 ? null : nearCacheWriteCommitDelay;
		if (!async && nearCacheWriteCommitDelay != null) {
			if (log != null) log.warn("redis-cache", "nearCacheWriteCommitDelay is ignored when nearCache=false (no async drain to delay)");
			nearCacheWriteCommitDelay = null;
		}

		host = caster.toString(arguments.get("host", "localhost"), "localhost");
		port = caster.toIntValue(arguments.get("port", null), 6379);

		// optional path to a Unix domain socket file; when set, host/port (and ssl) are ignored
		socketPath = caster.toString(arguments.get("socket", null), null);
		if (Util.isEmpty(socketPath, true)) socketPath = null;
		else socketPath = socketPath.trim();

		socketTimeout = caster.toIntValue(arguments.get("timeout", null), -1);
		if (socketTimeout == -1) socketTimeout = caster.toIntValue(arguments.get("socketTimeout", null), 2000);

		liveTimeout = caster.toLongValue(arguments.get("liveTimeout", null), 3600000L);
		idleTimeout = caster.toLongValue(arguments.get("idleTimeout", null), -1L);
		connTimeout = caster.toLongValue(arguments.get("connectionTimeout", null), -1);
		if (connTimeout == -1) connTimeout = caster.toLongValue(arguments.get("connectionAcquireTimeout", null), 5000L);

		username = caster.toString(arguments.get("username", null), null);
		if (Util.isEmpty(username)) username = null;

		password = caster.toString(arguments.get("password", null), null);
		if (Util.isEmpty(password)) password = null;

		ssl = caster.toBooleanValue(arguments.get("ssl", null), false);

		// secret manager
		secretName = caster.toString(arguments.get("secretName", null), null);
		if (Util.isEmpty(secretName)) secretName = caster.toString(arguments.get("awsSecretName", null), null);
		if (Util.isEmpty(secretName)) secretName = null;
		// we only care about the following values in case we have a secret name
		if (secretName != null) {
			region = caster.toString(arguments.get("region", null), null);
			if (Util.isEmpty(region)) region = caster.toString(arguments.get("awsRegion", null), null);
			if (Util.isEmpty(region)) region = null;

			accessKeyId = caster.toString(arguments.get("accessKeyId", null), null);
			if (Util.isEmpty(accessKeyId)) accessKeyId = caster.toString(arguments.get("awsAccessKeyId", null), null);
			if (Util.isEmpty(accessKeyId)) accessKeyId = caster.toString(arguments.get("accessKey", null), null);
			if (Util.isEmpty(accessKeyId)) accessKeyId = null;

			secretKey = caster.toString(arguments.get("secretKey", null), null);
			if (Util.isEmpty(secretKey)) secretKey = caster.toString(arguments.get("awsSecretKey", null), null);
			if (Util.isEmpty(secretKey)) secretKey = caster.toString(arguments.get("secretKeyId", null), null);
			if (Util.isEmpty(secretKey)) secretKey = null;
		}

		defaultExpire = caster.toIntValue(arguments.get("timeToLiveSeconds", null), 0);

		databaseIndex = caster.toIntValue(arguments.get("databaseIndex", null), -1);

		// key prefix (LDEV-4389): trimmed, and a separator is appended unless the value already ends with one
		keyPrefix = caster.toString(arguments.get("keyPrefix", null), null);
		if (Util.isEmpty(keyPrefix, true)) {
			keyPrefix = null;
			keyPrefixBytes = null;
		}
		else {
			keyPrefix = keyPrefix.trim();
			if (!keyPrefix.endsWith(":") && !keyPrefix.endsWith("/") && !keyPrefix.endsWith(".")) keyPrefix += ":";
			keyPrefixBytes = keyPrefix.getBytes(Coder.UTF8);
		}

		String logName = caster.toString(arguments.get("log", null), null);
		if (!Util.isEmpty(logName, true) && config != null) {
			logName = logName.trim();
			this.log = config.getLog(logName);
		}

		if (log != null) {
			log.debug("redis-cache", "configuration: host:" + host + ";port:" + port + ";socket:" + socketPath + ";socketTimeout:" + socketTimeout + ";liveTimeout:" + liveTimeout + ";idleTimeout:"
					+ idleTimeout + ";username:" + username + ";password:" + password + ";defaultExpire:" + defaultExpire + ";databaseIndex:" + databaseIndex + ";keyPrefix:" + keyPrefix + ";");
		}

		RedisPoolListener listener = new RedisPoolListenerNotifyOnReturn(token);

		if (username == null && secretName != null) {
			CredDat cred = SecretReciever.getCredential(secretName, region, accessKeyId, secretKey, false, false);
			pool = new RedisPool(
					new RedisFactory(cl, choose(host, cred.host), choose(port, cred.port), socketPath, cred.user, cred.pass, ssl, socketTimeout, idleTimeout, liveTimeout, databaseIndex, log),
					getPoolConfig(arguments), listener);

			// validate a connection
			Redis conn = null;
			try {
				conn = pool.borrowObject();
			}
			catch (Exception e) {
				// in case the connection does not work, we force an update on the credentials loaded from SM
				cred = SecretReciever.getCredential(secretName, region, accessKeyId, secretKey, true, true);
				pool = new RedisPool(new RedisFactory(cl, choose(host, cred.host), choose(port, cred.port), socketPath, cred.user, cred.pass, ssl, socketTimeout, idleTimeout, liveTimeout,
						databaseIndex, log), getPoolConfig(arguments), listener);
			}
			finally {
				releaseConnection(conn);
			}

		}
		else pool = new RedisPool(new RedisFactory(cl, host, port, socketPath, username, password, ssl, socketTimeout, idleTimeout, liveTimeout, databaseIndex, log), getPoolConfig(arguments),
				listener);

	}

	protected RedisPoolConfig getPoolConfig(Struct arguments) throws IOException {
		RedisPoolConfig config = new RedisPoolConfig();

		// TODO log pool config

		config.setBlockWhenExhausted(caster.toBooleanValue(arguments.get("blockWhenExhausted", null), BaseObjectPoolConfig.DEFAULT_BLOCK_WHEN_EXHAUSTED));
		String evictionPolicyClassName = caster.toString(arguments.get("evictionPolicyClassName", null), null);
		if (!Util.isEmpty(evictionPolicyClassName)) config.setEvictionPolicyClassName(evictionPolicyClassName);
		config.setFairness(caster.toBooleanValue(arguments.get("fairness", null), BaseObjectPoolConfig.DEFAULT_FAIRNESS));
		config.setLifo(caster.toBooleanValue(arguments.get("lifo", null), BaseObjectPoolConfig.DEFAULT_LIFO));
		config.setMaxIdle(caster.toIntValue(arguments.get("maxIdle", null), GenericObjectPoolConfig.DEFAULT_MAX_IDLE));
		int maxTotal = caster.toIntValue(arguments.get("maxTotal", null), GenericObjectPoolConfig.DEFAULT_MAX_TOTAL);
		config.setMaxTotal(maxTotal);
		config.setMaxWaitMillis(caster.toLongValue(arguments.get("maxWaitMillis", null), GenericObjectPoolConfig.DEFAULT_MAX_WAIT_MILLIS));
		config.setMinEvictableIdleTimeMillis(caster.toLongValue(arguments.get("minEvictableIdleTimeMillis", null), GenericObjectPoolConfig.DEFAULT_MIN_EVICTABLE_IDLE_TIME_MILLIS));
		config.setTimeBetweenEvictionRunsMillis(
				caster.toLongValue(arguments.get("timeBetweenEvictionRunsMillis", null), GenericObjectPoolConfig.DEFAULT_TIME_BETWEEN_EVICTION_RUNS_MILLIS));
		config.setMinIdle(caster.toIntValue(arguments.get("minIdle", null), 8));
		config.setNumTestsPerEvictionRun(caster.toIntValue(arguments.get("numTestsPerEvictionRun", null), GenericObjectPoolConfig.DEFAULT_NUM_TESTS_PER_EVICTION_RUN));
		config.setSoftMinEvictableIdleTimeMillis(
				caster.toLongValue(arguments.get("softMinEvictableIdleTimeMillis", null), GenericObjectPoolConfig.DEFAULT_SOFT_MIN_EVICTABLE_IDLE_TIME_MILLIS));

		Integer maxLowPrio = caster.toInteger(arguments.get("maxLowPriority", null), null);
		if (maxLowPrio != null) {
			if (maxLowPrio < 0) maxLowPrio = maxTotal + maxLowPrio;
			if (maxLowPrio < 1) maxLowPrio = null;
		}
		if (maxLowPrio == null) {
			maxLowPrio = maxTotal / 10;
			if (maxLowPrio == 0) maxLowPrio = maxTotal - 1;
			else maxLowPrio = maxTotal - maxLowPrio;
		}

		config.setMaxLowPriority(maxLowPrio);

		config.setTestOnCreate(false);
		config.setTestOnBorrow(true);
		config.setTestOnReturn(false);
		config.setTestWhileIdle(true);
		// config.setTestOnBorrow(caster.toBooleanValue(arguments.get("testOnBorrow", null), true));
		// config.setTestOnCreate(caster.toBooleanValue(arguments.get("testOnCreate", null),
		// GenericObjectPoolConfig.DEFAULT_TEST_ON_CREATE));
		// config.setTestOnReturn(caster.toBooleanValue(arguments.get("testOnReturn", null),
		// GenericObjectPoolConfig.DEFAULT_TEST_ON_RETURN));
		// config.setTestWhileIdle(caster.toBooleanValue(arguments.get("testWhileIdle", null),
		// GenericObjectPoolConfig.DEFAULT_TEST_WHILE_IDLE));
		return config;
	}

	@Override
	public CacheEntry getCacheEntry(String skey) throws IOException {
		long cnt = counter();
		byte[] bkey = toBKey(skey);
		if (async) {
			NearCacheEntry val = storage.get(bkey);
			if (val != null) {
				return val.copy(cl);
			}
			storage.doJoin(cnt, true);
		}
		Redis conn = getConnection();
		try {
			byte[] val = null;
			try {
				val = (byte[]) conn.call("GET", bkey);
			}
			catch (Exception e) {
				if (log != null) log.error("redis-cache", e);
				String msg = e.getMessage() + "";
				if (msg.startsWith("WRONGTYPE")) val = (byte[]) conn.call("LPOP", bkey);
			}
			if (val == null) throw new IOException("Cache key [" + skey + "] does not exists");

			return new RedisCacheEntry(this, bkey, Coder.evaluate(cl, val), val.length);
		}
		catch (SocketException se) {
			invalidateConnection(conn);
			conn = null;
			throw se;
		}
		catch (Exception e) {
			invalidateConnection(conn);
			conn = null;
			throw engine.getExceptionUtil().toIOException(e);
		}
		finally {
			releaseConnection(conn);
		}
	}

	public Struct getPoolInfo() {
		while (pool == null) {
			if (log != null) log.debug("redis-cache", "waiting for the pool");
			try {
				Thread.sleep(100);
			}
			catch (InterruptedException e) {
				if (log != null) log.error("redis-cache", e);
			}
		}
		Struct data = engine.getCreationUtil().createStruct();

		data.setEL("BorrowedCount", pool.getBorrowedCount());
		data.setEL("BlockWhenExhausted", pool.getBlockWhenExhausted());
		data.setEL("CreatedCount", pool.getCreatedCount());
		data.setEL("DestroyedByBorrowValidationCount", pool.getDestroyedByBorrowValidationCount());
		data.setEL("DestroyedByEvictorCount", pool.getDestroyedByEvictorCount());
		data.setEL("DestroyedCount", pool.getDestroyedCount());
		data.setEL("Fairness", pool.getFairness());
		data.setEL("Lifo", pool.getLifo());
		data.setEL("MaxBorrowWaitTimeMillis", pool.getMaxBorrowWaitTimeMillis());
		data.setEL("MaxIdle", pool.getMaxIdle());
		data.setEL("MaxTotal", pool.getMaxTotal());
		data.setEL("MaxLowPrio", pool.getMaxLowPriority());
		data.setEL("MaxWaitMillis", pool.getMaxWaitMillis());
		data.setEL("MeanActiveTimeMillis", pool.getMeanActiveTimeMillis());
		data.setEL("MeanBorrowWaitTimeMillis", pool.getMeanBorrowWaitTimeMillis());
		data.setEL("MeanIdleTimeMillis", pool.getMeanIdleTimeMillis());
		data.setEL("MinEvictableIdleTimeMillis", pool.getMinEvictableIdleTimeMillis());
		data.setEL("MinIdle", pool.getMinIdle());
		data.setEL("NumActive", pool.getNumActive());
		data.setEL("NumIdle", pool.getNumIdle());
		data.setEL("NumTestsPerEvictionRun", pool.getNumTestsPerEvictionRun());
		data.setEL("NumWaiters", pool.getNumWaiters());
		data.setEL("RemoveAbandonedOnBorrow", pool.getRemoveAbandonedOnBorrow());
		data.setEL("RemoveAbandonedOnMaintenance", pool.getRemoveAbandonedOnMaintenance());
		data.setEL("RemoveAbandonedTimeout", pool.getRemoveAbandonedTimeout());
		data.setEL("ReturnedCount", pool.getReturnedCount());
		data.setEL("SoftMinEvictableIdleTimeMillis", pool.getSoftMinEvictableIdleTimeMillis());
		data.setEL("TimeBetweenEvictionRunsMillis", pool.getTimeBetweenEvictionRunsMillis());

		return data;
	}

	DebugObject getDebugObject(Redis conn, byte[] bkey) throws IOException {
		Object res = conn.call("DEBUG", "OBJECT", bkey);
		DebugObject deObj = null;
		if (res instanceof byte[]) {
			deObj = InfoParser.parseDebugObject(null, new String((byte[]) res));
		}
		return deObj;
	}

	@Override
	public CacheEntry getCacheEntry(String skey, CacheEntry defaultValue) {
		long cnt = counter();
		byte[] bkey = toBKey(skey);
		if (async) {
			NearCacheEntry val = storage.get(bkey);
			if (val != null) {
				try {
					return val.copy(cl);
				}
				catch (IOException e) {
					return defaultValue;
				}
			}
			storage.doJoin(cnt, true);
		}
		Redis conn = null;
		try {
			conn = getConnection();
		}
		catch (IOException e1) {
			if (log != null) log.error("redis-cache", e1);
			return defaultValue;
		}
		try {
			byte[] val = null;
			try {
				val = (byte[]) conn.call("GET", bkey);
			}
			catch (Exception e) {
				if (log != null) log.error("redis-cache", e);
				String msg = e.getMessage() + "";
				if (msg.startsWith("WRONGTYPE")) val = (byte[]) conn.call("LPOP", bkey);
			}
			if (val == null) return defaultValue;

			return new RedisCacheEntry(this, bkey, Coder.evaluate(cl, val), val.length);
		}
		catch (Exception e) {
			if (log != null) log.error("redis-cache", e);
			invalidateConnection(conn);
			conn = null;
			return defaultValue;
		}
		finally {
			releaseConnectionEL(conn);
		}
	}

	@Override
	public void put(String key, Object val, Long idle, Long live) throws IOException {
		long cnt = counter();
		// expires
		int exp;
		if (live != null && live.longValue() > 0) {
			exp = (int) (live.longValue() / 1000);
			if (exp < 1) exp = 1;
		}
		else if (idle != null && idle.longValue() > 0) {
			exp = (int) (idle.longValue() / 1000);
			if (exp < 1) exp = 1;
		}
		else {
			exp = defaultExpire;
		}
		byte[] bkey = toBKey(key);

		if (async) {
			storage.put(bkey, val, exp, cnt);
		}
		else put(bkey, val, exp);
	}

	private void put(byte[] bkey, Object val, int exp) throws IOException {
		putBytes(bkey, Coder.serialize(val), exp);
	}

	void putBytes(byte[] bkey, byte[] serialized, int exp) throws IOException {

		Redis conn = getConnection();
		try {
			if (exp > 0) {
				conn.pipeline().call("SET", bkey, serialized).call("EXPIRE", bkey, Integer.toString(exp)).read();
			}
			else {
				conn.call("SET", bkey, serialized);
			}
		}
		catch (Exception e) {
			invalidateConnection(conn);
			conn = null;
			throw engine.getExceptionUtil().toIOException(e);
		}
		finally {
			releaseConnection(conn);
		}
	}

	@Override
	public boolean contains(String key) throws IOException {
		byte[] bkey = toBKey(key);
		if (async) {
			NearCacheEntry val = storage.get(bkey);
			if (val != null) return true;
		}
		Redis conn = getConnection();
		try {
			return engine.getCastUtil().toBooleanValue(conn.call("EXISTS", bkey));
		}
		catch (Exception e) {
			invalidateConnection(conn);
			conn = null;
			throw engine.getExceptionUtil().toIOException(e);
		}
		finally {
			releaseConnection(conn);
		}
	}

	@Override
	public boolean remove(String key) throws IOException {
		if (async) storage.doJoin(counter(), false);

		Redis conn = getConnection();
		try {
			return engine.getCastUtil().toBooleanValue(conn.call("DEL", toBKey(key)));
		}
		catch (Exception e) {
			invalidateConnection(conn);
			conn = null;
			throw engine.getExceptionUtil().toIOException(e);
		}
		finally {
			releaseConnection(conn);
		}
	}

	public boolean remove(String[] keys) throws IOException {
		if (keys == null || keys.length == 0) return false;
		if (async) storage.doJoin(counter(), false);
		Redis conn = getConnection();
		try {
			return engine.getCastUtil().toBooleanValue(conn.call("DEL", toBKeys(keys)));
		}
		catch (Exception e) {
			invalidateConnection(conn);
			conn = null;
			throw engine.getExceptionUtil().toIOException(e);
		}
		finally {
			releaseConnection(conn);
		}
	}

	@Override
	public int remove(CacheKeyFilter filter) throws IOException {
		if (async) storage.doJoin(counter(), false);
		Redis conn = getConnection();
		try {
			List<byte[]> lkeys = _bkeys(conn, filter);
			if (lkeys == null || lkeys.size() == 0) return 0;
			Long rtn = engine.getCastUtil().toLong(conn.call("DEL", lkeys), null);
			if (rtn == null) return 0;
			return rtn.intValue();
		}
		catch (Exception e) {
			invalidateConnection(conn);
			conn = null;
			throw engine.getExceptionUtil().toIOException(e);
		}
		finally {
			releaseConnection(conn);
		}
	}

	@Override
	public List<String> keys() throws IOException {
		if (async) storage.doJoin(counter(), false);
		Redis conn = getConnection();
		try {
			return toListStripPrefix(scan(conn, getPatternWithPrefix("*")));
		}
		catch (Exception e) {
			invalidateConnection(conn);
			conn = null;
			throw engine.getExceptionUtil().toIOException(e);
		}
		finally {
			releaseConnection(conn);
		}
	}

	// private Set<String> _keys(Jedis conn) throws IOException {
	// return conn.keys("*");
	// }

	@Override
	public List<String> keys(CacheKeyFilter filter) throws IOException {
		if (async) storage.doJoin(counter(), false);
		Redis conn = getConnection();
		try {
			return _skeys(conn, filter);
		}
		catch (Exception e) {
			invalidateConnection(conn);
			conn = null;
			throw engine.getExceptionUtil().toIOException(e);
		}
		finally {
			releaseConnection(conn);
		}
	}

	private List<byte[]> _bkeys(Redis conn, CacheKeyFilter filter) throws IOException {
		boolean isWildCardFilter = CacheUtil.isWildCardFiler(filter);
		boolean all = isWildCardFilter || CacheUtil.allowAll(filter);
		List<byte[]> skeys = scan(conn, getPatternWithPrefix(isWildCardFilter ? Coder.toKeyPattern(filter.toPattern()) : "*"));
		List<byte[]> list = new ArrayList<byte[]>();
		if (skeys.size() == 0) return list;

		Iterator<byte[]> it = skeys.iterator();
		byte[] key;
		while (it.hasNext()) {
			key = it.next();
			// the filter works with the key as the caller knows it, so without the prefix
			if (all || filter.accept(stripPrefix(key))) list.add(key);
		}
		return list;
	}

	private List<String> _skeys(Redis conn, CacheKeyFilter filter) throws IOException {
		boolean isWildCardFilter = CacheUtil.isWildCardFiler(filter);
		boolean all = isWildCardFilter || CacheUtil.allowAll(filter);
		List<byte[]> skeys = scan(conn, getPatternWithPrefix(isWildCardFilter ? Coder.toKeyPattern(filter.toPattern()) : "*"));
		List<String> list = new ArrayList<String>();
		if (skeys.size() == 0) return list;

		String key;
		for (byte[] bkey: skeys) {
			key = stripPrefix(bkey);
			if (all || filter.accept(key)) list.add(key);
		}
		return list;
	}

	/**
	 * Returns all keys matching the given glob pattern. Uses SCAN instead of KEYS, so a large keyspace
	 * is walked in small steps and does not block the Redis server for the whole duration (LDEV-4389).
	 * SCAN can return a key more than once, the result is de-duplicated.
	 */
	private List<byte[]> scan(Redis conn, String pattern) throws IOException {
		Set<ByteKey> found = new LinkedHashSet<ByteKey>();
		String cursor = "0";
		do {
			Object res = conn.call("SCAN", cursor, "MATCH", pattern, "COUNT", "1000");
			if (!(res instanceof List) || ((List<?>) res).size() < 2) throw new IOException("unexpected response from Redis for the SCAN command");
			List<?> arr = (List<?>) res;
			cursor = new String((byte[]) arr.get(0), Coder.UTF8);
			List<byte[]> batch = (List<byte[]>) arr.get(1);
			if (batch != null) {
				for (byte[] k: batch) {
					found.add(new ByteKey(k));
				}
			}
		}
		while (!"0".equals(cursor));

		List<byte[]> list = new ArrayList<byte[]>(found.size());
		for (ByteKey k: found) {
			list.add(k.data);
		}
		return list;
	}

	private static final class ByteKey {
		private final byte[] data;

		private ByteKey(byte[] data) {
			this.data = data;
		}

		@Override
		public boolean equals(Object o) {
			return o instanceof ByteKey && Arrays.equals(data, ((ByteKey) o).data);
		}

		@Override
		public int hashCode() {
			return Arrays.hashCode(data);
		}
	}

	/**
	 * Key as stored in Redis: normalized like before (trimmed, lowercase) and with the key prefix in front (LDEV-4389).
	 */
	private byte[] toBKey(String key) {
		return applyPrefix(Coder.toKey(key));
	}

	private byte[][] toBKeys(String[] keys) {
		byte[][] arr = Coder.toKeys(keys);
		if (keyPrefixBytes != null) {
			for (int i = 0; i < arr.length; i++) {
				arr[i] = applyPrefix(arr[i]);
			}
		}
		return arr;
	}

	/**
	 * Adds the key prefix (if there is one) in front of the key.
	 */
	protected byte[] applyPrefix(byte[] key) {
		if (keyPrefixBytes == null) return key;
		byte[] prefixed = new byte[keyPrefixBytes.length + key.length];
		System.arraycopy(keyPrefixBytes, 0, prefixed, 0, keyPrefixBytes.length);
		System.arraycopy(key, 0, prefixed, keyPrefixBytes.length, key.length);
		return prefixed;
	}

	/**
	 * Removes the key prefix (if there is one) from a key as stored in Redis and returns it as a String.
	 */
	protected String stripPrefix(byte[] key) {
		int len = prefixLength(key);
		return len == 0 ? new String(key, Coder.UTF8) : new String(key, len, key.length - len, Coder.UTF8);
	}

	/**
	 * Length of the key prefix in bytes if the key starts with it, otherwise 0.
	 */
	int prefixLength(byte[] key) {
		if (keyPrefixBytes == null || key.length < keyPrefixBytes.length) return 0;
		for (int i = 0; i < keyPrefixBytes.length; i++) {
			if (key[i] != keyPrefixBytes[i]) return 0;
		}
		return keyPrefixBytes.length;
	}

	/**
	 * Length of the key prefix in bytes, 0 if there is none.
	 */
	int prefixLength() {
		return keyPrefixBytes == null ? 0 : keyPrefixBytes.length;
	}

	/**
	 * Puts the key prefix in front of a glob pattern for SCAN. Glob characters in the prefix itself are escaped,
	 * so they match literally and the pattern can never reach into the keys of another prefix.
	 */
	protected String getPatternWithPrefix(String pattern) {
		if (keyPrefix == null) return pattern;
		StringBuilder sb = new StringBuilder(keyPrefix.length() + pattern.length() + 4);
		char c;
		for (int i = 0; i < keyPrefix.length(); i++) {
			c = keyPrefix.charAt(i);
			if (c == '*' || c == '?' || c == '[' || c == ']' || c == '\\') sb.append('\\');
			sb.append(c);
		}
		return sb.append(pattern).toString();
	}

	public String getKeyPrefix() {
		return keyPrefix;
	}

	private List<String> toListStripPrefix(Collection<byte[]> keys) {
		List<String> list = new ArrayList<String>();
		if (keys != null) {
			for (byte[] key: keys) {
				list.add(stripPrefix(key));
			}
		}
		return list;
	}

	@Override
	public List<CacheEntry> entries() throws IOException {
		return entries((CacheKeyFilter) null);
	}

	@Override
	public List<CacheEntry> entries(CacheKeyFilter filter) throws IOException {
		if (async) storage.doJoin(counter(), false);

		Redis conn = getConnection();
		try {
			List<byte[]> lkeys = _bkeys(conn, filter);
			List<CacheEntry> list = new ArrayList<CacheEntry>();

			if (lkeys == null || lkeys.size() == 0) return list;

			byte[][] keys = lkeys.toArray(new byte[lkeys.size()][]);

			List<byte[]> values = (List<byte[]>) conn.call("MGET", keys);
			if (keys.length == values.size()) { // because this is not atomar, it is possible that a key expired in meantime, but we try this way,
												// because it is much faster than the else solution
				int i = 0;
				byte[] k;
				for (byte[] val: values) {
					k = keys[i++];
					list.add(new RedisCacheEntry(this, k, val == null ? null : Coder.evaluate(cl, val), val == null ? 0 : val.length));
				}
			}
			else {
				byte[] val;
				for (byte[] key: keys) {
					val = null;
					try {
						val = (byte[]) conn.call("GET", key);
					}
					catch (Exception jde) {
						if (log != null) log.error("redis-cache", jde);
					}
					if (val != null) list.add(new RedisCacheEntry(this, key, Coder.evaluate(cl, val), val.length));
				}
			}
			return list;
		}
		catch (Exception e) {
			invalidateConnection(conn);
			conn = null;
			throw engine.getExceptionUtil().toIOException(e);
		}
		finally {
			releaseConnection(conn);
		}
	}

	// there was the wrong generic type defined in the older interface, because of that we do not define
	// a generic type at all here, just to be sure
	@Override
	public List values() throws IOException {
		return values((CacheKeyFilter) null);
	}

	// there was the wrong generic type defined in the older interface, because of that we do not define
	// a generic type at all here, just to be sure
	@Override
	public List values(CacheKeyFilter filter) throws IOException {
		if (async) storage.doJoin(counter(), false);
		Redis conn = getConnection();
		try {
			List<byte[]> lkeys = _bkeys(conn, filter);
			List<Object> list = new ArrayList<Object>();

			if (lkeys == null || lkeys.size() == 0) return list;

			List<byte[]> values = (List<byte[]>) conn.call("MGET", lkeys);
			for (byte[] val: values) {
				list.add(Coder.evaluate(cl, val));
			}
			return list;
		}
		catch (Exception e) {
			invalidateConnection(conn);
			conn = null;
			throw engine.getExceptionUtil().toIOException(e);
		}
		finally {
			releaseConnection(conn);
		}
	}

	@Override
	public long hitCount() {
		return 0; // TODO To change body of implemented methods use File | Settings | File Templates.
	}

	@Override
	public long missCount() {
		return 0; // TODO To change body of implemented methods use File | Settings | File Templates.
	}

	@Override
	public Struct getCustomInfo() throws IOException {
		if (async) storage.doJoin(counter(), false);
		Redis conn = getConnection();
		try {
			byte[] barr = (byte[]) conn.call("INFO");
			Struct data = barr == null ? engine.getCreationUtil().createStruct() : InfoParser.parse(CacheUtil.getInfo(this), new String((byte[]) conn.call("INFO"), Coder.UTF8));
			data.set("connectionPool", getPoolInfo());
			return data;
		}
		catch (Exception e) {
			invalidateConnection(conn);
			conn = null;
			throw engine.getExceptionUtil().toIOException(e);
		}
		finally {
			releaseConnection(conn);
		}
	}

	public static List<String> toList(Collection<byte[]> keys) throws IOException {
		List<String> list = new ArrayList<String>();
		if (keys != null) {
			Iterator<byte[]> it = keys.iterator();
			while (it.hasNext()) {
				list.add(new String(it.next(), Coder.UTF8));
			}
		}
		return list;
	}

	/*
	 * public static Array toArray(ClassLoader cl, Collection<byte[]> keys) throws IOException { Array
	 * array = CFMLEngineFactory.getInstance().getCreationUtil().createArray(); if (keys != null) {
	 * Iterator<byte[]> it = keys.iterator(); while (it.hasNext()) { array.appendEL(evalResult(cl,
	 * it.next())); } } return array; }
	 */

	// CachePro interface @Override
	public Cache decouple() {
		return this;
	}

	@Override
	public CacheEntry getQuiet(String key, CacheEntry defaultValue) {
		// TODO
		return getCacheEntry(key, defaultValue);
	}

	@Override
	public int clear() throws IOException {
		if (async) storage.doJoin(counter(), false);
		Redis conn = getConnection();
		try {
			List<byte[]> bkeys = scan(conn, getPatternWithPrefix("*"));
			if (bkeys.size() == 0) return 0;
			return engine.getCastUtil().toIntValue(conn.call("DEL", bkeys), 0);
		}
		catch (Exception e) {
			invalidateConnection(conn);
			conn = null;
			throw engine.getExceptionUtil().toIOException(e);
		}
		finally {
			releaseConnection(conn);
		}
	}

	protected Redis getConnection() throws IOException {
		return getConnection(false, 0);
	}

	protected Redis getConnection(boolean onlyIfSufficent, long timeout) throws IOException {
		long start = timeout > 0 ? System.currentTimeMillis() : 0;
		while (pool == null) {
			if (log != null) log.debug("redis-cache", "waiting for the pool");
			try {
				Thread.sleep(100);
			}
			catch (InterruptedException e) {
				if (log != null) log.error("redis-cache", e);
			}
		}

		if (log != null) {
			log.debug("redis-cache", "SocketUtil.getConnection before now actives : " + pool.getNumActive() + ", idle : " + pool.getNumIdle() + "; maxTotal: " + pool.getMaxTotal()
					+ "; MaxLowPriority: " + pool.getMaxLowPriority());
		}

		Redis redis = null;
		if (onlyIfSufficent) {
			synchronized (token) {
				do {
					if (redis != null) {
						try {
							pool.returnObject(redis);
						}
						catch (Exception e) {
							throw CFMLEngineFactory.getInstance().getExceptionUtil().toIOException(e);
						}
					}
					while (pool.getMaxLowPriority() <= pool.getNumActive()) {
						try {
							if (timeout > 0 && log != null) {
								log.debug("redis-cache", "wait for a connection to get free for low priority. actives : " + pool.getNumActive() + ", idle : " + pool.getNumIdle()
										+ "; maxTotal: " + pool.getMaxTotal() + "; MaxLowPriority: " + pool.getMaxLowPriority());
							}
							token.wait(3000);
							if (timeout > 0 && timeout < (System.currentTimeMillis() - start)) {
								throw new IOException("could not aquire a connection within the given time (connection timeout " + timeout + "ms) with low priority.");
							}
						}
						catch (Exception e) {
							throw CFMLEngineFactory.getInstance().getExceptionUtil().toIOException(e);
						}
					}
					redis = borrow(timeout);

				}
				while (pool.getMaxTotal() <= pool.getNumActive());

			}
		}
		else {
			redis = borrow(timeout);

		}

		if (log != null) {
			int actives = pool.getNumActive();
			int idle = pool.getNumIdle();
			log.debug("redis-cache", "SocketUtil.getConnection after now actives : " + actives + ", idle : " + idle);
		}

		return redis;
	}

	private Redis borrow(long timeout) throws IOException {
		try {
			Redis redis;
			if (timeout > 0) {
				redis = pool.borrowObject(timeout);
				if (redis == null) throw new IOException("could not aquire a connection within the given time (connection timeout " + timeout + "ms).");
				return redis;
			}
			redis = pool.borrowObject();
			if (redis == null) throw new IOException("could not aquire a lock.");
			return redis;
		}
		catch (Exception e) {
			throw CFMLEngineFactory.getInstance().getExceptionUtil().toIOException(e);
		}
	}

	protected void releaseConnection(Redis conn) throws IOException {
		if (conn == null) return;

		try {
			pool.returnObject(conn);
		}
		catch (Exception e) {
			if (log != null) log.error("redis-cache", e);
			Socket socket = conn.getSocket();
			if (socket != null) {
				try {
					socket.close();
				}
				catch (Exception ex) {
					if (log != null) log.error("redis-cache", ex);
				}
			}
			throw CFMLEngineFactory.getInstance().getExceptionUtil().toIOException(e);
		}
	}

	protected void releaseConnectionEL(Redis conn) {
		if (conn == null) return;
		try {
			pool.returnObject(conn);
		}
		catch (Exception e) {
			if (log != null) log.error("redis-cache", e);
			Socket socket = conn.getSocket();
			if (socket != null) {
				try {
					socket.close();
				}
				catch (Exception ex) {
					if (log != null) log.error("redis-cache", ex);
				}
			}
		}
	}

	/**
	 * Called by Lucee (via reflection, lucee.runtime.cache.CacheUtil.release) when this cache instance is released:
	 * when the cache connection is removed or replaced in the admin, on engine reset/shutdown and when application
	 * defined caches are released (LDEV-7151).
	 *
	 * Stops the near-cache storage thread, which first writes the entries still pending to Redis (bounded by a timeout),
	 * and then closes the Redis connection pool. Idempotent and thread-safe. Nothing changes while the cache is in use.
	 */
	public void release() {
		synchronized (releaseLock) {
			if (released) return;
			released = true;
		}
		if (async) storage.shutdown();
		RedisPool p = pool;
		if (p != null) {
			try {
				p.close();
			}
			catch (Exception e) {
				if (log != null) log.error("redis-cache", e);
			}
		}
	}

	// CachePro interface @Override
	public void verify() throws IOException {
		Redis conn = getConnection();
		try {
			String res = new String((byte[]) conn.call("PING"), Coder.UTF8);
			if ("PONG".equals(res)) return;

			throw new CacheException("Could connect to Redis, but Redis did not answer to the ping as expected (response:" + res + ")");
		}
		catch (Exception e) {
			invalidateConnection(conn);
			conn = null;
			throw engine.getExceptionUtil().toIOException(e);
		}
		finally {
			releaseConnection(conn);
		}
	}

	private static class Storage extends Thread {

		// Map overwrites on duplicate puts (LDEV-6327); queue preserves drain order.
		private final ConcurrentHashMap<ByteArrayWrapper, NearCacheEntry> entries;
		private final ConcurrentLinkedQueue<ByteArrayWrapper> drainQueue;
		private final RedisCache cache;
		private long current = Long.MIN_VALUE;
		private final Object tokenAddToNear = new Object();
		private final Object tokenAddToCache = new Object();

		// Retry delay after a failed drain: starts at the minimum and doubles on every consecutive failure
		// up to the maximum, so a Redis endpoint that is down is not hammered once a second (LDEV-6734).
		private static final long RETRY_DELAY_MIN = 1000L;
		private static final long RETRY_DELAY_MAX = 10000L;

		// true while the drain thread cannot write to Redis (endpoint down); volatile, read by the request threads in doJoin.
		private volatile boolean drainFailing = false;
		private long retryDelay = RETRY_DELAY_MIN;
		private long failureCount = 0;

		// LDEV-7151: set by shutdown(), read by the drain thread; volatile, never read on the request hot path
		private volatile boolean stopRequested = false;
		// how long shutdown() waits for the drain thread to write the pending entries and end
		private static final long SHUTDOWN_TIMEOUT = 5000L;

		public Storage(RedisCache cache) {
			this.cache = cache;
			this.entries = new ConcurrentHashMap<>();
			this.drainQueue = new ConcurrentLinkedQueue<>();
			setName("redis-near-cache-storage-" + Integer.toHexString(System.identityHashCode(cache)));
			// a released cache that was not shut down must not keep the JVM from exiting
			setDaemon(true);
		}

		/**
		 * Stops the drain thread (LDEV-7151). The thread writes the entries still pending first, shutdown() waits for that
		 * for up to SHUTDOWN_TIMEOUT ms. Safe to call more than once and from several threads.
		 */
		void shutdown() {
			stopRequested = true;
			// wake the thread wherever it waits: for new entries, in the retry backoff, or in the write-commit delay
			synchronized (tokenAddToNear) {
				tokenAddToNear.notifyAll();
			}
			synchronized (this) {
				this.notifyAll();
			}
			interrupt();
			// let callers waiting in doJoin re-evaluate
			synchronized (tokenAddToCache) {
				tokenAddToCache.notifyAll();
			}
			if (Thread.currentThread() == this || !isAlive()) return;
			try {
				join(SHUTDOWN_TIMEOUT);
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}

		public NearCacheEntry get(byte[] bkey) {
			return entries.get(new ByteArrayWrapper(bkey));
		}

		public long getCurrent() {
			return current;
		}

		public void doJoin(long count, boolean one) {
			// nothing gets drained anymore once the cache is released (LDEV-7151)
			if (stopRequested) return;

			long startCurr = getCurrent();
			// While the drain thread cannot reach Redis nothing will be drained, waiting would only block the
			// caller (up to 100 seconds) for no result. Go directly to Redis, which fails fast with the real error (LDEV-6734).
			if (drainFailing || startCurr > count || drainQueue.isEmpty()) {
				return;
			}

			// wait until it is done, but not to long in case of a constant stream
			int max = 100;
			long curr;
			// if we have entries, we wait until there are no entries anymore or they are newer than the request
			while (!stopRequested) {
				if (--max <= 0) {
					break;
				}
				curr = getCurrent();
				if (one && startCurr < curr) {
					break;
				}
				if (drainFailing || curr > count || drainQueue.isEmpty()) {
					break;
				}
				synchronized (tokenAddToCache) {
					try {
						tokenAddToCache.wait(1000);
					}
					catch (Exception e) {
						if (cache.log != null) cache.log.error("redis-cache", e);
						break;
					}
				}
			}
		}

		public void put(byte[] bkey, Object val, int exp, long count) throws IOException {
			// Serialise now so subsequent caller mutation cannot reach the cache (LDEV-4413 write-side).
			byte[] bytes = Coder.serialize(val);
			NearCacheEntry entry = new NearCacheEntry(bkey, null, exp, count, bytes).keyOffset(cache.prefixLength());
			ByteArrayWrapper wkey = new ByteArrayWrapper(bkey);
			entries.put(wkey, entry);
			drainQueue.offer(wkey);
			synchronized (tokenAddToNear) {
				tokenAddToNear.notifyAll();
			}
		}

		@Override
		public void run() {
			while (!stopRequested) {
				try {
					ByteArrayWrapper wkey;
					while (!stopRequested && (wkey = drainQueue.poll()) != null) {
						// Re-read from the map — a newer put may have overwritten since enqueue.
						NearCacheEntry entry = entries.get(wkey);
						if (entry == null) continue;
						current = entry.count();
						try {
							cache.putBytes(entry.getByteKey(), entry.serialized(), entry.getExpires());
						}
						catch (Throwable t) {
							// Re-offer so the entry isn't orphaned in the map forever. The outer
							// catch backs off; next iteration retries from the queue.
							drainQueue.offer(wkey);
							throw t;
						}
						entries.remove(wkey, entry);
						onDrainSuccess();
						synchronized (tokenAddToCache) {
							tokenAddToCache.notifyAll();
						}
					}
					synchronized (tokenAddToNear) {
						if (!stopRequested && drainQueue.isEmpty()) tokenAddToNear.wait();
					}

					if (cache.nearCacheWriteCommitDelay != null) {
						Thread.sleep(cache.nearCacheWriteCommitDelay);
					}
				}
				catch (Throwable e) {
					// interrupted by shutdown(): leave the loop and flush what is pending
					if (stopRequested) break;
					onDrainFailure(e);
					synchronized (this) {
						try {
							if (!stopRequested) this.wait(retryDelay); // slow down in case of an issue
						}
						catch (Exception ie) {
							if (stopRequested) break;
							if (cache.log != null) cache.log.error("redis-cache", ie);
						}
					}
					// let a waiting caller re-evaluate now that the drain state changed
					synchronized (tokenAddToCache) {
						tokenAddToCache.notifyAll();
					}
				}
			}
			flushOnShutdown();
		}

		/**
		 * Writes the entries still pending to Redis when the cache is released (LDEV-7151), so puts that were acknowledged
		 * from the near cache are not lost. Stops at the first failure (e.g. Redis down), the entries are then dropped.
		 */
		private void flushOnShutdown() {
			int flushed = 0;
			ByteArrayWrapper wkey;
			while ((wkey = drainQueue.poll()) != null) {
				NearCacheEntry entry = entries.get(wkey);
				if (entry == null) continue;
				try {
					cache.putBytes(entry.getByteKey(), entry.serialized(), entry.getExpires());
				}
				catch (Throwable t) {
					if (cache.log != null) cache.log.debug("redis-cache",
							"near cache storage stopped, " + entries.size() + " pending entries could not be written to Redis: " + t.getMessage());
					break;
				}
				entries.remove(wkey, entry);
				flushed++;
			}
			// let callers waiting in doJoin continue
			synchronized (tokenAddToCache) {
				tokenAddToCache.notifyAll();
			}
			if (cache.log != null) cache.log.debug("redis-cache", "near cache storage stopped, flushed " + flushed + " pending entries");
		}

		private void onDrainSuccess() {
			if (drainFailing) {
				if (cache.log != null) cache.log.info("redis-cache", "connection to Redis restored, near cache writes are drained again (after " + failureCount + " failed attempts)");
				drainFailing = false;
			}
			retryDelay = RETRY_DELAY_MIN;
			failureCount = 0;
		}

		private void onDrainFailure(Throwable t) {
			failureCount++;
			boolean first = !drainFailing;
			drainFailing = true;
			if (cache.log != null) {
				// log the full error only once per outage, the following attempts only at debug level, otherwise the log is flooded (LDEV-6734)
				if (first) {
					cache.log.error("redis-cache", "unable to write near cache entries to Redis, " + entries.size() + " entries pending, retrying in the background with an increasing delay (up to "
							+ RETRY_DELAY_MAX + "ms)");
					cache.log.error("redis-cache", t);
				}
				else cache.log.debug("redis-cache", "Redis still unreachable (attempt " + failureCount + ", " + entries.size() + " entries pending): " + t.getMessage());
			}
			if (!first) retryDelay = Math.min(retryDelay * 2, RETRY_DELAY_MAX);
		}

		private static final class ByteArrayWrapper {
			private final byte[] data;
			private final int hash;

			ByteArrayWrapper(byte[] data) {
				this.data = data;
				this.hash = Arrays.hashCode(data);
			}

			@Override
			public boolean equals(Object o) {
				if (this == o) return true;
				if (!(o instanceof ByteArrayWrapper)) return false;
				return Arrays.equals(data, ((ByteArrayWrapper) o).data);
			}

			@Override
			public int hashCode() {
				return hash;
			}
		}
	}

	public Object command(String... arguments) throws IOException {
		if (async) storage.doJoin(counter(), false);
		Redis conn = getConnection();
		try {
			return conn.call(Coder.toBytesArrays(arguments));
		}
		catch (Exception e) {
			invalidateConnection(conn);
			conn = null;
			throw engine.getExceptionUtil().toIOException(e);
		}
		finally {
			releaseConnection(conn);
		}
	}

	@Override
	public Object command(byte[][] arguments, boolean lowPrio) throws IOException {
		if (async) storage.doJoin(counter(), false);

		Redis conn = getConnection(lowPrio, this.connTimeout);
		try {
			return conn.call(arguments);
		}
		catch (Exception e) {
			invalidateConnection(conn);
			conn = null;
			throw engine.getExceptionUtil().toIOException(e);
		}
		finally {
			releaseConnection(conn);
		}
	}

	@Override
	public List<Object> command(List<byte[][]> arguments, boolean lowPrio) throws IOException {
		if (async) storage.doJoin(counter(), false);
		Redis conn = getConnection(lowPrio, this.connTimeout);
		try {
			Pipeline pl = conn.pipeline();
			for (byte[][] args: arguments) {
				pl.call(args);
			}
			return pl.read();
		}
		catch (Exception e) {
			invalidateConnection(conn);
			conn = null;
			throw engine.getExceptionUtil().toIOException(e);
		}
		finally {
			releaseConnection(conn);
		}
	}

	public void invalidateConnection(Redis conn) {
		try {
			if (conn != null) pool.invalidateObject(conn);
		}
		catch (Exception e) {
			if (log != null) log.error("redis-cache", e);
		}
	}

	public static synchronized long counter() {
		return ++counter;
	}

	public boolean isObjectSerialisationSupported() {
		return true;
	}

	private String choose(String v1, String v2) {
		if (!Util.isEmpty(v1, true)) return v1.trim();
		if (!Util.isEmpty(v2, true)) return v2.trim();
		return null;
	}

	private int choose(int v1, int v2) {
		if (v1 != 0) return v1;
		if (v2 != 0) return v2;
		return 0;
	}

}