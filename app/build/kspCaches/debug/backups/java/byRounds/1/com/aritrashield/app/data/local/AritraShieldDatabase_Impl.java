package com.aritrashield.app.data.local;

import androidx.annotation.NonNull;
import androidx.room.DatabaseConfiguration;
import androidx.room.InvalidationTracker;
import androidx.room.RoomDatabase;
import androidx.room.RoomOpenHelper;
import androidx.room.migration.AutoMigrationSpec;
import androidx.room.migration.Migration;
import androidx.room.util.DBUtil;
import androidx.room.util.TableInfo;
import androidx.sqlite.db.SupportSQLiteDatabase;
import androidx.sqlite.db.SupportSQLiteOpenHelper;
import java.lang.Class;
import java.lang.Override;
import java.lang.String;
import java.lang.SuppressWarnings;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.processing.Generated;

@Generated("androidx.room.RoomProcessor")
@SuppressWarnings({"unchecked", "deprecation"})
public final class AritraShieldDatabase_Impl extends AritraShieldDatabase {
  private volatile AppRuleDao _appRuleDao;

  private volatile DnsLogDao _dnsLogDao;

  private volatile BlocklistDao _blocklistDao;

  @Override
  @NonNull
  protected SupportSQLiteOpenHelper createOpenHelper(@NonNull final DatabaseConfiguration config) {
    final SupportSQLiteOpenHelper.Callback _openCallback = new RoomOpenHelper(config, new RoomOpenHelper.Delegate(1) {
      @Override
      public void createAllTables(@NonNull final SupportSQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS `app_rules` (`packageName` TEXT NOT NULL, `uid` INTEGER NOT NULL, `appName` TEXT NOT NULL, `isSystemApp` INTEGER NOT NULL, `wifiAllowed` INTEGER NOT NULL, `mobileAllowed` INTEGER NOT NULL, `backgroundBlocked` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`packageName`))");
        db.execSQL("CREATE TABLE IF NOT EXISTS `dns_logs` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `domain` TEXT NOT NULL, `packageName` TEXT NOT NULL, `appName` TEXT NOT NULL, `queryType` TEXT NOT NULL, `isBlocked` INTEGER NOT NULL, `matchedList` TEXT, `timestamp` INTEGER NOT NULL)");
        db.execSQL("CREATE TABLE IF NOT EXISTS `blocklists` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `url` TEXT NOT NULL, `description` TEXT NOT NULL, `domainCount` INTEGER NOT NULL, `isEnabled` INTEGER NOT NULL, `isCustom` INTEGER NOT NULL, `lastUpdated` INTEGER NOT NULL)");
        db.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)");
        db.execSQL("INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, 'e6fe86a85b924dd27925b5d80233940f')");
      }

      @Override
      public void dropAllTables(@NonNull final SupportSQLiteDatabase db) {
        db.execSQL("DROP TABLE IF EXISTS `app_rules`");
        db.execSQL("DROP TABLE IF EXISTS `dns_logs`");
        db.execSQL("DROP TABLE IF EXISTS `blocklists`");
        final List<? extends RoomDatabase.Callback> _callbacks = mCallbacks;
        if (_callbacks != null) {
          for (RoomDatabase.Callback _callback : _callbacks) {
            _callback.onDestructiveMigration(db);
          }
        }
      }

      @Override
      public void onCreate(@NonNull final SupportSQLiteDatabase db) {
        final List<? extends RoomDatabase.Callback> _callbacks = mCallbacks;
        if (_callbacks != null) {
          for (RoomDatabase.Callback _callback : _callbacks) {
            _callback.onCreate(db);
          }
        }
      }

      @Override
      public void onOpen(@NonNull final SupportSQLiteDatabase db) {
        mDatabase = db;
        internalInitInvalidationTracker(db);
        final List<? extends RoomDatabase.Callback> _callbacks = mCallbacks;
        if (_callbacks != null) {
          for (RoomDatabase.Callback _callback : _callbacks) {
            _callback.onOpen(db);
          }
        }
      }

      @Override
      public void onPreMigrate(@NonNull final SupportSQLiteDatabase db) {
        DBUtil.dropFtsSyncTriggers(db);
      }

      @Override
      public void onPostMigrate(@NonNull final SupportSQLiteDatabase db) {
      }

      @Override
      @NonNull
      public RoomOpenHelper.ValidationResult onValidateSchema(
          @NonNull final SupportSQLiteDatabase db) {
        final HashMap<String, TableInfo.Column> _columnsAppRules = new HashMap<String, TableInfo.Column>(8);
        _columnsAppRules.put("packageName", new TableInfo.Column("packageName", "TEXT", true, 1, null, TableInfo.CREATED_FROM_ENTITY));
        _columnsAppRules.put("uid", new TableInfo.Column("uid", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY));
        _columnsAppRules.put("appName", new TableInfo.Column("appName", "TEXT", true, 0, null, TableInfo.CREATED_FROM_ENTITY));
        _columnsAppRules.put("isSystemApp", new TableInfo.Column("isSystemApp", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY));
        _columnsAppRules.put("wifiAllowed", new TableInfo.Column("wifiAllowed", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY));
        _columnsAppRules.put("mobileAllowed", new TableInfo.Column("mobileAllowed", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY));
        _columnsAppRules.put("backgroundBlocked", new TableInfo.Column("backgroundBlocked", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY));
        _columnsAppRules.put("updatedAt", new TableInfo.Column("updatedAt", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY));
        final HashSet<TableInfo.ForeignKey> _foreignKeysAppRules = new HashSet<TableInfo.ForeignKey>(0);
        final HashSet<TableInfo.Index> _indicesAppRules = new HashSet<TableInfo.Index>(0);
        final TableInfo _infoAppRules = new TableInfo("app_rules", _columnsAppRules, _foreignKeysAppRules, _indicesAppRules);
        final TableInfo _existingAppRules = TableInfo.read(db, "app_rules");
        if (!_infoAppRules.equals(_existingAppRules)) {
          return new RoomOpenHelper.ValidationResult(false, "app_rules(com.aritrashield.app.data.local.AppRuleEntity).\n"
                  + " Expected:\n" + _infoAppRules + "\n"
                  + " Found:\n" + _existingAppRules);
        }
        final HashMap<String, TableInfo.Column> _columnsDnsLogs = new HashMap<String, TableInfo.Column>(8);
        _columnsDnsLogs.put("id", new TableInfo.Column("id", "INTEGER", true, 1, null, TableInfo.CREATED_FROM_ENTITY));
        _columnsDnsLogs.put("domain", new TableInfo.Column("domain", "TEXT", true, 0, null, TableInfo.CREATED_FROM_ENTITY));
        _columnsDnsLogs.put("packageName", new TableInfo.Column("packageName", "TEXT", true, 0, null, TableInfo.CREATED_FROM_ENTITY));
        _columnsDnsLogs.put("appName", new TableInfo.Column("appName", "TEXT", true, 0, null, TableInfo.CREATED_FROM_ENTITY));
        _columnsDnsLogs.put("queryType", new TableInfo.Column("queryType", "TEXT", true, 0, null, TableInfo.CREATED_FROM_ENTITY));
        _columnsDnsLogs.put("isBlocked", new TableInfo.Column("isBlocked", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY));
        _columnsDnsLogs.put("matchedList", new TableInfo.Column("matchedList", "TEXT", false, 0, null, TableInfo.CREATED_FROM_ENTITY));
        _columnsDnsLogs.put("timestamp", new TableInfo.Column("timestamp", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY));
        final HashSet<TableInfo.ForeignKey> _foreignKeysDnsLogs = new HashSet<TableInfo.ForeignKey>(0);
        final HashSet<TableInfo.Index> _indicesDnsLogs = new HashSet<TableInfo.Index>(0);
        final TableInfo _infoDnsLogs = new TableInfo("dns_logs", _columnsDnsLogs, _foreignKeysDnsLogs, _indicesDnsLogs);
        final TableInfo _existingDnsLogs = TableInfo.read(db, "dns_logs");
        if (!_infoDnsLogs.equals(_existingDnsLogs)) {
          return new RoomOpenHelper.ValidationResult(false, "dns_logs(com.aritrashield.app.data.local.DnsLogEntity).\n"
                  + " Expected:\n" + _infoDnsLogs + "\n"
                  + " Found:\n" + _existingDnsLogs);
        }
        final HashMap<String, TableInfo.Column> _columnsBlocklists = new HashMap<String, TableInfo.Column>(8);
        _columnsBlocklists.put("id", new TableInfo.Column("id", "INTEGER", true, 1, null, TableInfo.CREATED_FROM_ENTITY));
        _columnsBlocklists.put("name", new TableInfo.Column("name", "TEXT", true, 0, null, TableInfo.CREATED_FROM_ENTITY));
        _columnsBlocklists.put("url", new TableInfo.Column("url", "TEXT", true, 0, null, TableInfo.CREATED_FROM_ENTITY));
        _columnsBlocklists.put("description", new TableInfo.Column("description", "TEXT", true, 0, null, TableInfo.CREATED_FROM_ENTITY));
        _columnsBlocklists.put("domainCount", new TableInfo.Column("domainCount", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY));
        _columnsBlocklists.put("isEnabled", new TableInfo.Column("isEnabled", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY));
        _columnsBlocklists.put("isCustom", new TableInfo.Column("isCustom", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY));
        _columnsBlocklists.put("lastUpdated", new TableInfo.Column("lastUpdated", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY));
        final HashSet<TableInfo.ForeignKey> _foreignKeysBlocklists = new HashSet<TableInfo.ForeignKey>(0);
        final HashSet<TableInfo.Index> _indicesBlocklists = new HashSet<TableInfo.Index>(0);
        final TableInfo _infoBlocklists = new TableInfo("blocklists", _columnsBlocklists, _foreignKeysBlocklists, _indicesBlocklists);
        final TableInfo _existingBlocklists = TableInfo.read(db, "blocklists");
        if (!_infoBlocklists.equals(_existingBlocklists)) {
          return new RoomOpenHelper.ValidationResult(false, "blocklists(com.aritrashield.app.data.local.BlocklistEntity).\n"
                  + " Expected:\n" + _infoBlocklists + "\n"
                  + " Found:\n" + _existingBlocklists);
        }
        return new RoomOpenHelper.ValidationResult(true, null);
      }
    }, "e6fe86a85b924dd27925b5d80233940f", "b2056664ee056681d866383af29f68d3");
    final SupportSQLiteOpenHelper.Configuration _sqliteConfig = SupportSQLiteOpenHelper.Configuration.builder(config.context).name(config.name).callback(_openCallback).build();
    final SupportSQLiteOpenHelper _helper = config.sqliteOpenHelperFactory.create(_sqliteConfig);
    return _helper;
  }

  @Override
  @NonNull
  protected InvalidationTracker createInvalidationTracker() {
    final HashMap<String, String> _shadowTablesMap = new HashMap<String, String>(0);
    final HashMap<String, Set<String>> _viewTables = new HashMap<String, Set<String>>(0);
    return new InvalidationTracker(this, _shadowTablesMap, _viewTables, "app_rules","dns_logs","blocklists");
  }

  @Override
  public void clearAllTables() {
    super.assertNotMainThread();
    final SupportSQLiteDatabase _db = super.getOpenHelper().getWritableDatabase();
    try {
      super.beginTransaction();
      _db.execSQL("DELETE FROM `app_rules`");
      _db.execSQL("DELETE FROM `dns_logs`");
      _db.execSQL("DELETE FROM `blocklists`");
      super.setTransactionSuccessful();
    } finally {
      super.endTransaction();
      _db.query("PRAGMA wal_checkpoint(FULL)").close();
      if (!_db.inTransaction()) {
        _db.execSQL("VACUUM");
      }
    }
  }

  @Override
  @NonNull
  protected Map<Class<?>, List<Class<?>>> getRequiredTypeConverters() {
    final HashMap<Class<?>, List<Class<?>>> _typeConvertersMap = new HashMap<Class<?>, List<Class<?>>>();
    _typeConvertersMap.put(AppRuleDao.class, AppRuleDao_Impl.getRequiredConverters());
    _typeConvertersMap.put(DnsLogDao.class, DnsLogDao_Impl.getRequiredConverters());
    _typeConvertersMap.put(BlocklistDao.class, BlocklistDao_Impl.getRequiredConverters());
    return _typeConvertersMap;
  }

  @Override
  @NonNull
  public Set<Class<? extends AutoMigrationSpec>> getRequiredAutoMigrationSpecs() {
    final HashSet<Class<? extends AutoMigrationSpec>> _autoMigrationSpecsSet = new HashSet<Class<? extends AutoMigrationSpec>>();
    return _autoMigrationSpecsSet;
  }

  @Override
  @NonNull
  public List<Migration> getAutoMigrations(
      @NonNull final Map<Class<? extends AutoMigrationSpec>, AutoMigrationSpec> autoMigrationSpecs) {
    final List<Migration> _autoMigrations = new ArrayList<Migration>();
    return _autoMigrations;
  }

  @Override
  public AppRuleDao appRuleDao() {
    if (_appRuleDao != null) {
      return _appRuleDao;
    } else {
      synchronized(this) {
        if(_appRuleDao == null) {
          _appRuleDao = new AppRuleDao_Impl(this);
        }
        return _appRuleDao;
      }
    }
  }

  @Override
  public DnsLogDao dnsLogDao() {
    if (_dnsLogDao != null) {
      return _dnsLogDao;
    } else {
      synchronized(this) {
        if(_dnsLogDao == null) {
          _dnsLogDao = new DnsLogDao_Impl(this);
        }
        return _dnsLogDao;
      }
    }
  }

  @Override
  public BlocklistDao blocklistDao() {
    if (_blocklistDao != null) {
      return _blocklistDao;
    } else {
      synchronized(this) {
        if(_blocklistDao == null) {
          _blocklistDao = new BlocklistDao_Impl(this);
        }
        return _blocklistDao;
      }
    }
  }
}
