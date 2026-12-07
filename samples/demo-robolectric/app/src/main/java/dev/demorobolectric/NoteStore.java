package dev.demorobolectric;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

/** Notes in SQLite, which Robolectric runs either natively or through Java shadows. */
public final class NoteStore extends SQLiteOpenHelper {
    public NoteStore(Context context) {
        super(context, null, null, 1);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE notes (text TEXT NOT NULL)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {}

    public void add(String text) {
        ContentValues values = new ContentValues();
        values.put("text", text);
        getWritableDatabase().insert("notes", null, values);
    }

    public int count() {
        try (Cursor cursor = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM notes", null)) {
            cursor.moveToFirst();
            return cursor.getInt(0);
        }
    }
}
