package com.aritrashield.app.data.local;

import android.database.Cursor;
import android.os.CancellationSignal;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.room.CoroutinesRoom;
import androidx.room.EntityInsertionAdapter;
import androidx.room.RoomDatabase;
import androidx.room.RoomSQLiteQuery;
import androidx.room.SharedSQLiteStatement;
import androidx.room.util.CursorUtil;
import androidx.room.util.DBUtil;
import androidx.sqlite.db.SupportSQLiteStatement;
import java.lang.Class;
import java.lang.Exception;
import java.lang.Integer;
import java.lang.Object;
import java.lang.Override;
import java.lang.String;
import java.lang.SuppressWarnings;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import javax.annotation.processing.Generated;
import kotlin.Unit;
import kotlin.coroutines.Continuation;
import kotlinx.coroutines.flow.Flow;

@Generated("androidx.room.RoomProcessor")
@SuppressWarnings({"unchecked", "deprecation"})
public final class AppRuleDao_Impl implements AppRuleDao {
  private final RoomDatabase __db;

  private final EntityInsertionAdapter<AppRuleEntity> __insertionAdapterOfAppRuleEntity;

  private final SharedSQLiteStatement __preparedStmtOfUpdateWifiAllowed;

  private final SharedSQLiteStatement __preparedStmtOfUpdateMobileAllowed;

  private final SharedSQLiteStatement __preparedStmtOfBlockAllUserBackground;

  private final SharedSQLiteStatement __preparedStmtOfResetAllRules;

  private final SharedSQLiteStatement __preparedStmtOfClearAll;

  public AppRuleDao_Impl(@NonNull final RoomDatabase __db) {
    this.__db = __db;
    this.__insertionAdapterOfAppRuleEntity = new EntityInsertionAdapter<AppRuleEntity>(__db) {
      @Override
      @NonNull
      protected String createQuery() {
        return "INSERT OR REPLACE INTO `app_rules` (`packageName`,`uid`,`appName`,`isSystemApp`,`wifiAllowed`,`mobileAllowed`,`backgroundBlocked`,`updatedAt`) VALUES (?,?,?,?,?,?,?,?)";
      }

      @Override
      protected void bind(@NonNull final SupportSQLiteStatement statement,
          @NonNull final AppRuleEntity entity) {
        statement.bindString(1, entity.getPackageName());
        statement.bindLong(2, entity.getUid());
        statement.bindString(3, entity.getAppName());
        final int _tmp = entity.isSystemApp() ? 1 : 0;
        statement.bindLong(4, _tmp);
        final int _tmp_1 = entity.getWifiAllowed() ? 1 : 0;
        statement.bindLong(5, _tmp_1);
        final int _tmp_2 = entity.getMobileAllowed() ? 1 : 0;
        statement.bindLong(6, _tmp_2);
        final int _tmp_3 = entity.getBackgroundBlocked() ? 1 : 0;
        statement.bindLong(7, _tmp_3);
        statement.bindLong(8, entity.getUpdatedAt());
      }
    };
    this.__preparedStmtOfUpdateWifiAllowed = new SharedSQLiteStatement(__db) {
      @Override
      @NonNull
      public String createQuery() {
        final String _query = "UPDATE app_rules SET wifiAllowed = ?, updatedAt = ? WHERE packageName = ?";
        return _query;
      }
    };
    this.__preparedStmtOfUpdateMobileAllowed = new SharedSQLiteStatement(__db) {
      @Override
      @NonNull
      public String createQuery() {
        final String _query = "UPDATE app_rules SET mobileAllowed = ?, updatedAt = ? WHERE packageName = ?";
        return _query;
      }
    };
    this.__preparedStmtOfBlockAllUserBackground = new SharedSQLiteStatement(__db) {
      @Override
      @NonNull
      public String createQuery() {
        final String _query = "UPDATE app_rules SET backgroundBlocked = ?, updatedAt = ? WHERE isSystemApp = 0";
        return _query;
      }
    };
    this.__preparedStmtOfResetAllRules = new SharedSQLiteStatement(__db) {
      @Override
      @NonNull
      public String createQuery() {
        final String _query = "UPDATE app_rules SET wifiAllowed = 1, mobileAllowed = 1, backgroundBlocked = 0, updatedAt = ?";
        return _query;
      }
    };
    this.__preparedStmtOfClearAll = new SharedSQLiteStatement(__db) {
      @Override
      @NonNull
      public String createQuery() {
        final String _query = "DELETE FROM app_rules";
        return _query;
      }
    };
  }

  @Override
  public Object upsertRule(final AppRuleEntity rule, final Continuation<? super Unit> $completion) {
    return CoroutinesRoom.execute(__db, true, new Callable<Unit>() {
      @Override
      @NonNull
      public Unit call() throws Exception {
        __db.beginTransaction();
        try {
          __insertionAdapterOfAppRuleEntity.insert(rule);
          __db.setTransactionSuccessful();
          return Unit.INSTANCE;
        } finally {
          __db.endTransaction();
        }
      }
    }, $completion);
  }

  @Override
  public Object upsertRules(final List<AppRuleEntity> rules,
      final Continuation<? super Unit> $completion) {
    return CoroutinesRoom.execute(__db, true, new Callable<Unit>() {
      @Override
      @NonNull
      public Unit call() throws Exception {
        __db.beginTransaction();
        try {
          __insertionAdapterOfAppRuleEntity.insert(rules);
          __db.setTransactionSuccessful();
          return Unit.INSTANCE;
        } finally {
          __db.endTransaction();
        }
      }
    }, $completion);
  }

  @Override
  public Object updateWifiAllowed(final String packageName, final boolean allowed,
      final long timestamp, final Continuation<? super Unit> $completion) {
    return CoroutinesRoom.execute(__db, true, new Callable<Unit>() {
      @Override
      @NonNull
      public Unit call() throws Exception {
        final SupportSQLiteStatement _stmt = __preparedStmtOfUpdateWifiAllowed.acquire();
        int _argIndex = 1;
        final int _tmp = allowed ? 1 : 0;
        _stmt.bindLong(_argIndex, _tmp);
        _argIndex = 2;
        _stmt.bindLong(_argIndex, timestamp);
        _argIndex = 3;
        _stmt.bindString(_argIndex, packageName);
        try {
          __db.beginTransaction();
          try {
            _stmt.executeUpdateDelete();
            __db.setTransactionSuccessful();
            return Unit.INSTANCE;
          } finally {
            __db.endTransaction();
          }
        } finally {
          __preparedStmtOfUpdateWifiAllowed.release(_stmt);
        }
      }
    }, $completion);
  }

  @Override
  public Object updateMobileAllowed(final String packageName, final boolean allowed,
      final long timestamp, final Continuation<? super Unit> $completion) {
    return CoroutinesRoom.execute(__db, true, new Callable<Unit>() {
      @Override
      @NonNull
      public Unit call() throws Exception {
        final SupportSQLiteStatement _stmt = __preparedStmtOfUpdateMobileAllowed.acquire();
        int _argIndex = 1;
        final int _tmp = allowed ? 1 : 0;
        _stmt.bindLong(_argIndex, _tmp);
        _argIndex = 2;
        _stmt.bindLong(_argIndex, timestamp);
        _argIndex = 3;
        _stmt.bindString(_argIndex, packageName);
        try {
          __db.beginTransaction();
          try {
            _stmt.executeUpdateDelete();
            __db.setTransactionSuccessful();
            return Unit.INSTANCE;
          } finally {
            __db.endTransaction();
          }
        } finally {
          __preparedStmtOfUpdateMobileAllowed.release(_stmt);
        }
      }
    }, $completion);
  }

  @Override
  public Object blockAllUserBackground(final boolean blocked, final long timestamp,
      final Continuation<? super Unit> $completion) {
    return CoroutinesRoom.execute(__db, true, new Callable<Unit>() {
      @Override
      @NonNull
      public Unit call() throws Exception {
        final SupportSQLiteStatement _stmt = __preparedStmtOfBlockAllUserBackground.acquire();
        int _argIndex = 1;
        final int _tmp = blocked ? 1 : 0;
        _stmt.bindLong(_argIndex, _tmp);
        _argIndex = 2;
        _stmt.bindLong(_argIndex, timestamp);
        try {
          __db.beginTransaction();
          try {
            _stmt.executeUpdateDelete();
            __db.setTransactionSuccessful();
            return Unit.INSTANCE;
          } finally {
            __db.endTransaction();
          }
        } finally {
          __preparedStmtOfBlockAllUserBackground.release(_stmt);
        }
      }
    }, $completion);
  }

  @Override
  public Object resetAllRules(final long timestamp, final Continuation<? super Unit> $completion) {
    return CoroutinesRoom.execute(__db, true, new Callable<Unit>() {
      @Override
      @NonNull
      public Unit call() throws Exception {
        final SupportSQLiteStatement _stmt = __preparedStmtOfResetAllRules.acquire();
        int _argIndex = 1;
        _stmt.bindLong(_argIndex, timestamp);
        try {
          __db.beginTransaction();
          try {
            _stmt.executeUpdateDelete();
            __db.setTransactionSuccessful();
            return Unit.INSTANCE;
          } finally {
            __db.endTransaction();
          }
        } finally {
          __preparedStmtOfResetAllRules.release(_stmt);
        }
      }
    }, $completion);
  }

  @Override
  public Object clearAll(final Continuation<? super Unit> $completion) {
    return CoroutinesRoom.execute(__db, true, new Callable<Unit>() {
      @Override
      @NonNull
      public Unit call() throws Exception {
        final SupportSQLiteStatement _stmt = __preparedStmtOfClearAll.acquire();
        try {
          __db.beginTransaction();
          try {
            _stmt.executeUpdateDelete();
            __db.setTransactionSuccessful();
            return Unit.INSTANCE;
          } finally {
            __db.endTransaction();
          }
        } finally {
          __preparedStmtOfClearAll.release(_stmt);
        }
      }
    }, $completion);
  }

  @Override
  public Flow<List<AppRuleEntity>> observeAllRules() {
    final String _sql = "SELECT * FROM app_rules ORDER BY appName COLLATE NOCASE ASC";
    final RoomSQLiteQuery _statement = RoomSQLiteQuery.acquire(_sql, 0);
    return CoroutinesRoom.createFlow(__db, false, new String[] {"app_rules"}, new Callable<List<AppRuleEntity>>() {
      @Override
      @NonNull
      public List<AppRuleEntity> call() throws Exception {
        final Cursor _cursor = DBUtil.query(__db, _statement, false, null);
        try {
          final int _cursorIndexOfPackageName = CursorUtil.getColumnIndexOrThrow(_cursor, "packageName");
          final int _cursorIndexOfUid = CursorUtil.getColumnIndexOrThrow(_cursor, "uid");
          final int _cursorIndexOfAppName = CursorUtil.getColumnIndexOrThrow(_cursor, "appName");
          final int _cursorIndexOfIsSystemApp = CursorUtil.getColumnIndexOrThrow(_cursor, "isSystemApp");
          final int _cursorIndexOfWifiAllowed = CursorUtil.getColumnIndexOrThrow(_cursor, "wifiAllowed");
          final int _cursorIndexOfMobileAllowed = CursorUtil.getColumnIndexOrThrow(_cursor, "mobileAllowed");
          final int _cursorIndexOfBackgroundBlocked = CursorUtil.getColumnIndexOrThrow(_cursor, "backgroundBlocked");
          final int _cursorIndexOfUpdatedAt = CursorUtil.getColumnIndexOrThrow(_cursor, "updatedAt");
          final List<AppRuleEntity> _result = new ArrayList<AppRuleEntity>(_cursor.getCount());
          while (_cursor.moveToNext()) {
            final AppRuleEntity _item;
            final String _tmpPackageName;
            _tmpPackageName = _cursor.getString(_cursorIndexOfPackageName);
            final int _tmpUid;
            _tmpUid = _cursor.getInt(_cursorIndexOfUid);
            final String _tmpAppName;
            _tmpAppName = _cursor.getString(_cursorIndexOfAppName);
            final boolean _tmpIsSystemApp;
            final int _tmp;
            _tmp = _cursor.getInt(_cursorIndexOfIsSystemApp);
            _tmpIsSystemApp = _tmp != 0;
            final boolean _tmpWifiAllowed;
            final int _tmp_1;
            _tmp_1 = _cursor.getInt(_cursorIndexOfWifiAllowed);
            _tmpWifiAllowed = _tmp_1 != 0;
            final boolean _tmpMobileAllowed;
            final int _tmp_2;
            _tmp_2 = _cursor.getInt(_cursorIndexOfMobileAllowed);
            _tmpMobileAllowed = _tmp_2 != 0;
            final boolean _tmpBackgroundBlocked;
            final int _tmp_3;
            _tmp_3 = _cursor.getInt(_cursorIndexOfBackgroundBlocked);
            _tmpBackgroundBlocked = _tmp_3 != 0;
            final long _tmpUpdatedAt;
            _tmpUpdatedAt = _cursor.getLong(_cursorIndexOfUpdatedAt);
            _item = new AppRuleEntity(_tmpPackageName,_tmpUid,_tmpAppName,_tmpIsSystemApp,_tmpWifiAllowed,_tmpMobileAllowed,_tmpBackgroundBlocked,_tmpUpdatedAt);
            _result.add(_item);
          }
          return _result;
        } finally {
          _cursor.close();
        }
      }

      @Override
      protected void finalize() {
        _statement.release();
      }
    });
  }

  @Override
  public Object getAllRules(final Continuation<? super List<AppRuleEntity>> $completion) {
    final String _sql = "SELECT * FROM app_rules";
    final RoomSQLiteQuery _statement = RoomSQLiteQuery.acquire(_sql, 0);
    final CancellationSignal _cancellationSignal = DBUtil.createCancellationSignal();
    return CoroutinesRoom.execute(__db, false, _cancellationSignal, new Callable<List<AppRuleEntity>>() {
      @Override
      @NonNull
      public List<AppRuleEntity> call() throws Exception {
        final Cursor _cursor = DBUtil.query(__db, _statement, false, null);
        try {
          final int _cursorIndexOfPackageName = CursorUtil.getColumnIndexOrThrow(_cursor, "packageName");
          final int _cursorIndexOfUid = CursorUtil.getColumnIndexOrThrow(_cursor, "uid");
          final int _cursorIndexOfAppName = CursorUtil.getColumnIndexOrThrow(_cursor, "appName");
          final int _cursorIndexOfIsSystemApp = CursorUtil.getColumnIndexOrThrow(_cursor, "isSystemApp");
          final int _cursorIndexOfWifiAllowed = CursorUtil.getColumnIndexOrThrow(_cursor, "wifiAllowed");
          final int _cursorIndexOfMobileAllowed = CursorUtil.getColumnIndexOrThrow(_cursor, "mobileAllowed");
          final int _cursorIndexOfBackgroundBlocked = CursorUtil.getColumnIndexOrThrow(_cursor, "backgroundBlocked");
          final int _cursorIndexOfUpdatedAt = CursorUtil.getColumnIndexOrThrow(_cursor, "updatedAt");
          final List<AppRuleEntity> _result = new ArrayList<AppRuleEntity>(_cursor.getCount());
          while (_cursor.moveToNext()) {
            final AppRuleEntity _item;
            final String _tmpPackageName;
            _tmpPackageName = _cursor.getString(_cursorIndexOfPackageName);
            final int _tmpUid;
            _tmpUid = _cursor.getInt(_cursorIndexOfUid);
            final String _tmpAppName;
            _tmpAppName = _cursor.getString(_cursorIndexOfAppName);
            final boolean _tmpIsSystemApp;
            final int _tmp;
            _tmp = _cursor.getInt(_cursorIndexOfIsSystemApp);
            _tmpIsSystemApp = _tmp != 0;
            final boolean _tmpWifiAllowed;
            final int _tmp_1;
            _tmp_1 = _cursor.getInt(_cursorIndexOfWifiAllowed);
            _tmpWifiAllowed = _tmp_1 != 0;
            final boolean _tmpMobileAllowed;
            final int _tmp_2;
            _tmp_2 = _cursor.getInt(_cursorIndexOfMobileAllowed);
            _tmpMobileAllowed = _tmp_2 != 0;
            final boolean _tmpBackgroundBlocked;
            final int _tmp_3;
            _tmp_3 = _cursor.getInt(_cursorIndexOfBackgroundBlocked);
            _tmpBackgroundBlocked = _tmp_3 != 0;
            final long _tmpUpdatedAt;
            _tmpUpdatedAt = _cursor.getLong(_cursorIndexOfUpdatedAt);
            _item = new AppRuleEntity(_tmpPackageName,_tmpUid,_tmpAppName,_tmpIsSystemApp,_tmpWifiAllowed,_tmpMobileAllowed,_tmpBackgroundBlocked,_tmpUpdatedAt);
            _result.add(_item);
          }
          return _result;
        } finally {
          _cursor.close();
          _statement.release();
        }
      }
    }, $completion);
  }

  @Override
  public Object getRule(final String packageName,
      final Continuation<? super AppRuleEntity> $completion) {
    final String _sql = "SELECT * FROM app_rules WHERE packageName = ? LIMIT 1";
    final RoomSQLiteQuery _statement = RoomSQLiteQuery.acquire(_sql, 1);
    int _argIndex = 1;
    _statement.bindString(_argIndex, packageName);
    final CancellationSignal _cancellationSignal = DBUtil.createCancellationSignal();
    return CoroutinesRoom.execute(__db, false, _cancellationSignal, new Callable<AppRuleEntity>() {
      @Override
      @Nullable
      public AppRuleEntity call() throws Exception {
        final Cursor _cursor = DBUtil.query(__db, _statement, false, null);
        try {
          final int _cursorIndexOfPackageName = CursorUtil.getColumnIndexOrThrow(_cursor, "packageName");
          final int _cursorIndexOfUid = CursorUtil.getColumnIndexOrThrow(_cursor, "uid");
          final int _cursorIndexOfAppName = CursorUtil.getColumnIndexOrThrow(_cursor, "appName");
          final int _cursorIndexOfIsSystemApp = CursorUtil.getColumnIndexOrThrow(_cursor, "isSystemApp");
          final int _cursorIndexOfWifiAllowed = CursorUtil.getColumnIndexOrThrow(_cursor, "wifiAllowed");
          final int _cursorIndexOfMobileAllowed = CursorUtil.getColumnIndexOrThrow(_cursor, "mobileAllowed");
          final int _cursorIndexOfBackgroundBlocked = CursorUtil.getColumnIndexOrThrow(_cursor, "backgroundBlocked");
          final int _cursorIndexOfUpdatedAt = CursorUtil.getColumnIndexOrThrow(_cursor, "updatedAt");
          final AppRuleEntity _result;
          if (_cursor.moveToFirst()) {
            final String _tmpPackageName;
            _tmpPackageName = _cursor.getString(_cursorIndexOfPackageName);
            final int _tmpUid;
            _tmpUid = _cursor.getInt(_cursorIndexOfUid);
            final String _tmpAppName;
            _tmpAppName = _cursor.getString(_cursorIndexOfAppName);
            final boolean _tmpIsSystemApp;
            final int _tmp;
            _tmp = _cursor.getInt(_cursorIndexOfIsSystemApp);
            _tmpIsSystemApp = _tmp != 0;
            final boolean _tmpWifiAllowed;
            final int _tmp_1;
            _tmp_1 = _cursor.getInt(_cursorIndexOfWifiAllowed);
            _tmpWifiAllowed = _tmp_1 != 0;
            final boolean _tmpMobileAllowed;
            final int _tmp_2;
            _tmp_2 = _cursor.getInt(_cursorIndexOfMobileAllowed);
            _tmpMobileAllowed = _tmp_2 != 0;
            final boolean _tmpBackgroundBlocked;
            final int _tmp_3;
            _tmp_3 = _cursor.getInt(_cursorIndexOfBackgroundBlocked);
            _tmpBackgroundBlocked = _tmp_3 != 0;
            final long _tmpUpdatedAt;
            _tmpUpdatedAt = _cursor.getLong(_cursorIndexOfUpdatedAt);
            _result = new AppRuleEntity(_tmpPackageName,_tmpUid,_tmpAppName,_tmpIsSystemApp,_tmpWifiAllowed,_tmpMobileAllowed,_tmpBackgroundBlocked,_tmpUpdatedAt);
          } else {
            _result = null;
          }
          return _result;
        } finally {
          _cursor.close();
          _statement.release();
        }
      }
    }, $completion);
  }

  @Override
  public Flow<Integer> observeBlockedRuleCount() {
    final String _sql = "SELECT COUNT(*) FROM app_rules WHERE wifiAllowed = 0 OR mobileAllowed = 0";
    final RoomSQLiteQuery _statement = RoomSQLiteQuery.acquire(_sql, 0);
    return CoroutinesRoom.createFlow(__db, false, new String[] {"app_rules"}, new Callable<Integer>() {
      @Override
      @NonNull
      public Integer call() throws Exception {
        final Cursor _cursor = DBUtil.query(__db, _statement, false, null);
        try {
          final Integer _result;
          if (_cursor.moveToFirst()) {
            final int _tmp;
            _tmp = _cursor.getInt(0);
            _result = _tmp;
          } else {
            _result = 0;
          }
          return _result;
        } finally {
          _cursor.close();
        }
      }

      @Override
      protected void finalize() {
        _statement.release();
      }
    });
  }

  @NonNull
  public static List<Class<?>> getRequiredConverters() {
    return Collections.emptyList();
  }
}
