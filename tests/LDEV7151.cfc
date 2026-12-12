component extends="org.lucee.cfml.test.LuceeTestCase" labels="redis" {

	// LDEV-7151: when a Redis cache is released (here: the cache connection is removed in the admin), the near-cache
	// storage thread has to stop, and near-cache writes that are still pending have to be flushed to Redis first.
	// The idea of a graceful shutdown comes from bpamiri's lucee/extension-redis #18.

	variables.cacheName = "ldev7151_release";
	variables.direct = "ldev7151_direct";
	variables.prefix = "ldev7151-" & lcase( hash( createUUID(), "quick" ) );
	// after a drain cycle the storage thread sleeps this long, so a put done during that sleep stays pending
	variables.commitDelay = 20000;

	function isNotSupported() {
		var redis = server.getDatasource( "redis" );
		return structCount( redis ) eq 0;
	}

	private void function defineCache( required string name, required struct custom ) {
		var redis = server.getDatasource( "redis" );
		arguments.custom.host = redis.server;
		arguments.custom.port = redis.port;
		arguments.custom.socketTimeout = 2000;
		admin
			action="updateCacheConnection"
			type="server"
			password=server.SERVERADMINPASSWORD
			class="lucee.extension.io.cache.redis.simple.RedisCache"
			maven="org.lucee:redis:#server.system.environment.EXTENSION_VERSION#"
			name=arguments.name
			custom=arguments.custom
			default=""
			readonly=false
			storage=false;
	}

	private void function removeCache( required string name ) {
		try {
			admin action="removeCacheConnection" type="server" password=server.SERVERADMINPASSWORD name=arguments.name;
		}
		catch ( any e ) {}
	}

	// names of the live near-cache storage threads
	private array function storageThreads() {
		var result = [];
		for ( var t in createObject( "java", "java.lang.Thread" ).getAllStackTraces().keySet() ) {
			if ( t.isAlive() && t.getName().startsWith( "redis-near-cache-storage-" ) ) arrayAppend( result, t.getName() );
		}
		return result;
	}

	// keys stored in Redis under our prefix, read through a cache without prefix and without near cache
	private array function rawKeys() {
		return cacheGetAllIds( "#variables.prefix#:*", variables.direct );
	}

	function afterAll() {
		if ( isNotSupported() ) return;
		removeCache( variables.cacheName );
		removeCache( variables.direct );
	}

	function run( testResults, testBox ) {
		describe( "LDEV-7151: release of a Redis cache with near cache", function() {

			it( title="removing the cache stops its near-cache storage thread and flushes pending writes", skip=isNotSupported(), body=function( currentSpec ) {
				defineCache( variables.direct, { "nearCache": false } );
				var before = storageThreads();
				defineCache( variables.cacheName, { "nearCache": true, "keyPrefix": variables.prefix, "nearCacheWriteCommitDelay": variables.commitDelay } );

				var mine = [];
				var pendingKey = "pending-#createUUID()#";
				try {
					// first put: drained after the first write-commit delay, afterwards the storage thread waits and then sleeps again
					cachePut( id: "first-#createUUID()#", value: "v", cacheName: variables.cacheName );
					var deadline = getTickCount() + variables.commitDelay + 10000;
					while ( arrayLen( rawKeys() ) < 1 && getTickCount() < deadline ) sleep( 100 );
					expect( arrayLen( rawKeys() ) ).toBe( 1, "first put should have been drained to Redis" );

					mine = storageThreads().filter( function( n ) { return !before.findNoCase( n ); } );
					expect( arrayLen( mine ) ).toBeGTE( 1, "a near-cache storage thread should be running" );

					// second put: stays pending in the near cache while the storage thread sleeps
					cachePut( id: pendingKey, value: "written before release", cacheName: variables.cacheName );
					sleep( 500 );
					expect( arrayLen( rawKeys() ) ).toBe( 1, "second put should still be pending in the near cache" );
				}
				finally {
					removeCache( variables.cacheName );
				}

				// the storage thread of the released cache ends
				var deadline2 = getTickCount() + 10000;
				var alive = [];
				do {
					alive = storageThreads().filter( function( n ) { return mine.findNoCase( n ); } );
					if ( arrayLen( alive ) ) sleep( 100 );
				} while ( arrayLen( alive ) && getTickCount() < deadline2 );
				expect( alive ).toBeEmpty( "near-cache storage thread still running after the cache was released: #serializeJSON( alive )#" );

				// the pending write was flushed to Redis before the thread stopped
				expect( arrayLen( rawKeys() ) ).toBe( 2, "pending near-cache write was not flushed to Redis on release" );
				cacheClear( "#variables.prefix#:*", variables.direct );
			} );
		} );
	}
}
