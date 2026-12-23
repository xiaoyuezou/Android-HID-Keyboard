package dev.openhid.keyboard;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.ArrayList;
import java.util.List;

/** Local mappings for tags whose printed identifiers differ from their hardware UID. */
public final class TagMappingStore extends SQLiteOpenHelper {
    private static final String TABLE = "tag_mapping";

    public TagMappingStore(Context context) {
        super(context.getApplicationContext(), "tag_mappings.db", null, 1);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE " + TABLE + " (uid TEXT PRIMARY KEY NOT NULL, "
                + "value TEXT NOT NULL)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        throw new IllegalStateException("Unsupported mapping database version");
    }

    public String get(String uid) {
        try (Cursor cursor = getReadableDatabase().query(TABLE, new String[]{"value"},
                "uid=?", new String[]{TagMappingTsv.normalizeUid(uid)},
                null, null, null)) {
            return cursor.moveToFirst() ? cursor.getString(0) : null;
        }
    }

    public void put(String uid, String value) {
        String key = TagMappingTsv.normalizeUid(uid);
        TagMappingTsv.validateValue(value);
        ContentValues row = new ContentValues();
        row.put("uid", key);
        row.put("value", value);
        if (getWritableDatabase().insertWithOnConflict(TABLE, null, row,
                SQLiteDatabase.CONFLICT_REPLACE) == -1) {
            throw new IllegalStateException("无法保存标签映射");
        }
    }

    public void remove(String uid) {
        getWritableDatabase().delete(TABLE, "uid=?",
                new String[]{TagMappingTsv.normalizeUid(uid)});
    }

    public int count() {
        try (Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT count(*) FROM " + TABLE, null)) {
            cursor.moveToFirst();
            return cursor.getInt(0);
        }
    }

    public List<TagMappingTsv.Entry> all() {
        List<TagMappingTsv.Entry> rows = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().query(TABLE,
                new String[]{"uid", "value"}, null, null, null, null, "uid")) {
            while (cursor.moveToNext()) {
                rows.add(new TagMappingTsv.Entry(cursor.getString(0), cursor.getString(1)));
            }
        }
        return rows;
    }

    public int importEntries(List<TagMappingTsv.Entry> entries) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            for (TagMappingTsv.Entry entry : entries) {
                String uid = TagMappingTsv.normalizeUid(entry.uid);
                TagMappingTsv.validateValue(entry.value);
                ContentValues row = new ContentValues();
                row.put("uid", uid);
                row.put("value", entry.value);
                if (db.insertWithOnConflict(TABLE, null, row,
                        SQLiteDatabase.CONFLICT_REPLACE) == -1) {
                    throw new IllegalStateException("无法导入标签映射");
                }
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        return entries.size();
    }
}
