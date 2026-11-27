package com.example.redmirawinspector;

import android.app.Activity;
import android.content.ContentUris;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.util.Size;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/** Gallery containing only photos developed and published by Darkroom Phone. */
public class GalleryActivity extends Activity {
    private final List<Uri> photos = new ArrayList<>();
    private GridView grid;
    private TextView empty;
    private boolean viewingPhoto = false;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        showGrid();
    }

    @Override protected void onResume() {
        super.onResume();
        if (!viewingPhoto && grid != null) loadPhotos();
    }

    private int dp(float value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    private void showGrid() {
        viewingPhoto = false;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xff101010);

        TextView header = new TextView(this);
        header.setText("  ‹     DARKROOM PHONE     PHOTOS");
        header.setTextColor(0xffffffff);
        header.setTextSize(17);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(8), 0, dp(8), 0);
        header.setBackgroundColor(0xff202020);
        header.setOnClickListener(v -> finish());
        root.addView(header, new LinearLayout.LayoutParams(-1, dp(56)));

        grid = new GridView(this);
        grid.setNumColumns(3);
        grid.setHorizontalSpacing(dp(2));
        grid.setVerticalSpacing(dp(2));
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        grid.setBackgroundColor(0xff101010);
        root.addView(grid, new LinearLayout.LayoutParams(-1, 0, 1f));

        empty = new TextView(this);
        empty.setText("No developed photos yet.\nTake a picture and it will appear here.");
        empty.setTextColor(0xffcccccc);
        empty.setTextSize(15);
        empty.setGravity(Gravity.CENTER);
        empty.setVisibility(View.GONE);
        root.addView(empty, new LinearLayout.LayoutParams(-1, 0, 1f));

        setContentView(root);
        loadPhotos();
    }

    private void loadPhotos() {
        photos.clear();
        String[] projection = {
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DATE_ADDED
        };
        String selection;
        String[] selectionArgs;
        if (Build.VERSION.SDK_INT >= 29) {
            selection = MediaStore.Images.Media.RELATIVE_PATH + "=? AND "
                    + MediaStore.Images.Media.MIME_TYPE + "!=?";
            selectionArgs = new String[]{"DCIM/Darkroom Phone/", "image/x-adobe-dng"};
        } else {
            selection = MediaStore.Images.Media.DATA + " LIKE ? AND "
                    + MediaStore.Images.Media.MIME_TYPE + "!=?";
            selectionArgs = new String[]{"%/DCIM/Darkroom Phone/%", "image/x-adobe-dng"};
        }

        try (Cursor cursor = getContentResolver().query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection, selection, selectionArgs,
                MediaStore.Images.Media.DATE_ADDED + " DESC")) {
            if (cursor != null) {
                int idColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID);
                while (cursor.moveToNext()) {
                    long id = cursor.getLong(idColumn);
                    photos.add(ContentUris.withAppendedId(
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id));
                }
            }
        } catch (RuntimeException e) {
            if (empty != null) empty.setText("Could not read Darkroom Phone photos: " + e.getMessage());
        }

        if (grid != null) {
            grid.setAdapter(new PhotoAdapter());
            boolean hasPhotos = !photos.isEmpty();
            grid.setVisibility(hasPhotos ? View.VISIBLE : View.GONE);
            empty.setVisibility(hasPhotos ? View.GONE : View.VISIBLE);
        }
    }

    private Bitmap loadBitmap(Uri uri, int targetWidth, int targetHeight) {
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                return getContentResolver().loadThumbnail(
                        uri, new Size(Math.max(1, targetWidth), Math.max(1, targetHeight)), null);
            } catch (Exception ignored) { }
        }
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            BitmapFactory.decodeStream(in, null, bounds);
        } catch (Exception e) {
            return null;
        }
        int sample = 1;
        while (bounds.outWidth / (sample * 2) >= targetWidth
                && bounds.outHeight / (sample * 2) >= targetHeight) sample *= 2;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            return BitmapFactory.decodeStream(in, null, options);
        } catch (Exception e) {
            return null;
        }
    }

    private void showPhoto(Uri uri) {
        viewingPhoto = true;
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xff000000);

        ImageView image = new ImageView(this);
        image.setBackgroundColor(0xff000000);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        FrameLayout.LayoutParams imageParams = new FrameLayout.LayoutParams(-1, -1);
        root.addView(image, imageParams);

        TextView back = new TextView(this);
        back.setText("‹  Back to photos");
        back.setTextColor(0xffffffff);
        back.setTextSize(16);
        back.setGravity(Gravity.CENTER_VERTICAL);
        back.setPadding(dp(16), 0, dp(16), 0);
        back.setBackgroundColor(0xaa202020);
        back.setOnClickListener(v -> showGrid());
        FrameLayout.LayoutParams backParams = new FrameLayout.LayoutParams(
                -1, dp(56), Gravity.TOP);
        root.addView(back, backParams);
        setContentView(root);

        int width = getResources().getDisplayMetrics().widthPixels;
        int height = getResources().getDisplayMetrics().heightPixels;
        new Thread(() -> {
            Bitmap bitmap = loadBitmap(uri, width, height);
            runOnUiThread(() -> {
                if (viewingPhoto && image.getParent() != null) {
                    if (bitmap != null) image.setImageBitmap(bitmap);
                    else emptyMessageOnViewer(root, "Could not open this photo");
                } else if (bitmap != null && !bitmap.isRecycled()) {
                    bitmap.recycle();
                }
            });
        }, "darkroom-gallery-image").start();
    }

    private void emptyMessageOnViewer(FrameLayout root, String message) {
        TextView text = new TextView(this);
        text.setText(message);
        text.setTextColor(0xffffffff);
        text.setGravity(Gravity.CENTER);
        root.addView(text, new FrameLayout.LayoutParams(-1, -1));
    }

    @Override public void onBackPressed() {
        if (viewingPhoto) showGrid();
        else super.onBackPressed();
    }

    private final class PhotoAdapter extends BaseAdapter {
        @Override public int getCount() { return photos.size(); }
        @Override public Object getItem(int position) { return photos.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override public View getView(int position, View recycled, ViewGroup parent) {
            ImageView image = recycled instanceof ImageView
                    ? (ImageView) recycled : new ImageView(GalleryActivity.this);
            image.setLayoutParams(new GridView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(118)));
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            image.setBackgroundColor(0xff292929);
            image.setImageBitmap(null);
            Uri uri = photos.get(position);
            image.setTag(uri);
            image.setOnClickListener(v -> showPhoto(uri));
            new Thread(() -> {
                Bitmap bitmap = loadBitmap(uri, dp(240), dp(240));
                runOnUiThread(() -> {
                    if (bitmap != null && uri.equals(image.getTag())) {
                        image.setImageBitmap(bitmap);
                    } else if (bitmap != null && !bitmap.isRecycled()) {
                        bitmap.recycle();
                    }
                });
            }, "darkroom-gallery-thumb").start();
            return image;
        }
    }
}
