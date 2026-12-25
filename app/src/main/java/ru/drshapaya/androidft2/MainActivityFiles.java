package ru.drshapaya.androidft2;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.pdf.PdfDocument;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.json.JSONObject;

final class MainActivityFiles {
    private static final int REQ_RECOVERY_ORIGINAL = 76;
    private static final float[] PNG_QUALITY_SCALES = {2f, 4f, 6f, 10f, 16f};
    private static final long[] PNG_QUALITY_MAX_PIXELS = {
        4_000_000L,
        8_000_000L,
        16_000_000L,
        32_000_000L,
        64_000_000L
    };
    private static final String[] PNG_DETAIL_NAMES = {"Компактная", "Обычная", "Высокая", "Очень высокая", "Максимальная"};
    private static final float[] PNG_FONT_SCALES = {0.92f, 0.96f, 1.00f, 1.06f, 1.10f};

    private final MainActivity activity;
    private String pendingPdfPage = "A4";
    private boolean pendingPdfLandscape = true;
    private int pendingPdfScale = 100;
    private boolean pendingPdfMonochrome = false;
    private String pendingPdfFrame = RewardCatalog.STANDARD;
    private int pendingPngQuality = 2;
    private TreeImageExport pendingImageExport;
    private Dialog pngDialog;
    private Dialog exportMenuDialog;
    private Dialog pdfDialog;
    private boolean pendingPdfFit = true;
    private boolean shareExport;
    private final TreeImportPicker importPicker;
    private boolean importing;
    private boolean closed;
    private final java.util.concurrent.ExecutorService mediaImporter = java.util.concurrent.Executors.newSingleThreadExecutor();
    private Dialog importProgress;
    private Dialog importConfirmation;
    private Thread importThread;
    private File pendingVerifiedTree;
    private TreeState pendingVerifiedTreeState;
    private boolean preparingTreeExport;

    private static final class ExportStyleChoice {
        final String id;
        final String title;
        final int price;
        final boolean owned;

        ExportStyleChoice(String id, String title, int price, boolean owned) {
            this.id = id;
            this.title = title;
            this.price = price;
            this.owned = owned;
        }
    }

    MainActivityFiles(MainActivity activity) {
        this.activity = activity;
        importPicker = new TreeImportPicker(activity, this);
    }

    void close() {
        closed = true;
        if (pendingVerifiedTree != null) pendingVerifiedTree.delete();
        pendingVerifiedTree = null;
        pendingVerifiedTreeState = null;
        if (importThread != null) importThread.interrupt();
        for (Runnable pending : mediaImporter.shutdownNow()) RuStoreReviewPrompter.cancelOperation(pending);
        importPicker.close();
        if (importProgress != null) importProgress.dismiss();
        if (importConfirmation != null) importConfirmation.dismiss();
        if (exportMenuDialog != null) exportMenuDialog.dismiss();
        if (pdfDialog != null) pdfDialog.dismiss();
        if (pngDialog != null) pngDialog.dismiss();
        if (pendingImageExport != null) {
            pendingImageExport.close();
            pendingImageExport = null;
        }
    }

    void openImport() { if (activity.hasOnlineTreeBinding() || activity.requireEditingEnabled()) importPicker.open(); }

    boolean isImportInProgress() {
        return importing || (importConfirmation != null && importConfirmation.isShowing());
    }

    void installFileDrop(View root) {
        root.setOnDragListener((view, event) -> {
            switch (event.getAction()) {
                case android.view.DragEvent.ACTION_DRAG_STARTED:
                    return event.getClipDescription() != null
                        && (event.getClipDescription().hasMimeType("application/*")
                            || event.getClipDescription().hasMimeType("text/*"));
                case android.view.DragEvent.ACTION_DROP:
                    ClipData clip = event.getClipData();
                    if (clip == null || clip.getItemCount() != 1 || clip.getItemAt(0).getUri() == null) {
                        activity.toast("Перетащите один файл дерева"); return true;
                    }
                    android.view.DragAndDropPermissions permission = activity.requestDragAndDropPermissions(event);
                    importFromUri(clip.getItemAt(0).getUri(), permission);
                    return true;
                default: return true;
            }
        });
    }

    void openExport(int requestCode, String type, String filename) {
        if (requestCode == MainActivity.REQ_EXPORT_FTREE) {
            prepareTreeExport(TreeStateCopier.copy(activity.state), filename, shareExport);
            return;
        }
        openExportDestination(requestCode, type, filename, shareExport && requestCode != REQ_RECOVERY_ORIGINAL);
    }

    private void openExportDestination(int requestCode, String type, String filename, boolean share) {
        openExportDestination(requestCode, type, filename, share, false);
    }

    private void openExportDestination(int requestCode, String type, String filename, boolean share, boolean zipTransport) {
        if (share) {
            String unique = filename.replace("family-tree-", "family-tree-" + Long.toHexString(System.nanoTime()) + "-");
            dispatchExport(requestCode, zipTransport ? TreeShareProvider.zipUriFor(unique) : TreeShareProvider.uriFor(unique));
            return;
        }
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(type);
        intent.putExtra(Intent.EXTRA_TITLE, filename);
        activity.startActivityForResult(intent, requestCode);
    }

    private void prepareTreeExport(TreeState snapshot, String filename, boolean share) {
        prepareTreeExport(snapshot, filename, share, false);
    }

    private void prepareTreeExport(TreeState snapshot, String filename, boolean share, boolean zipTransport) {
        if (preparingTreeExport || pendingVerifiedTree != null) {
            activity.toast("Дождитесь окончания подготовки файла");
            return;
        }
        preparingTreeExport = true;
        activity.toast("Создание .ftree…");
        new Thread(() -> {
            try {
                File archive = TreePackageIO.createVerified(snapshot, activity.store, snapshot.readerMode ? "view" : "copy");
                activity.runOnUiThread(() -> {
                    preparingTreeExport = false;
                    if (closed || activity.isFinishing() || activity.isDestroyed()) { archive.delete(); return; }
                    pendingVerifiedTree = archive;
                    pendingVerifiedTreeState = snapshot;
                    try {
                        openExportDestination(MainActivity.REQ_EXPORT_FTREE, TreePackageIO.MIME_TYPE, filename, share, zipTransport);
                    } catch (RuntimeException error) {
                        pendingVerifiedTree = null;
                        pendingVerifiedTreeState = null;
                        archive.delete();
                        activity.toast("Экспорт не выполнен: " + safeError(error));
                    }
                });
            } catch (Exception error) {
                activity.runOnUiThread(() -> {
                    preparingTreeExport = false;
                    activity.toast("Экспорт не выполнен: " + safeError(error));
                });
            }
        }, "tree-package-prepare").start();
    }

    void showSaveMenu() { showFormatMenu(false); }

    void showExportMenu() { showFormatMenu(true); }

    void showPngSaveSettings() { shareExport = false; showPngSettings(); }

    private void showFormatMenu(boolean share) {
        shareExport = share;
        Dialog dialog = new Dialog(activity);
        exportMenuDialog = dialog;
        dialog.setOnDismissListener(ignored -> {
            if (exportMenuDialog == dialog) exportMenuDialog = null;
        });
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout shell = new LinearLayout(activity);
        shell.setOrientation(LinearLayout.VERTICAL);
        shell.setPadding(activity.dp(16), activity.dp(14), activity.dp(16), activity.dp(16));
        shell.setBackground(activity.panelBg(
            Color.rgb(250, 252, 253),
            activity.dp(18),
            Color.argb(56, 63, 82, 94)));

        LinearLayout header = new LinearLayout(activity);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = versionText(share ? "Отправить дерево" : "Сохранить файл", 21, Color.rgb(28, 34, 38), true);
        header.addView(title, new LinearLayout.LayoutParams(0, activity.dp(48), 1));
        TextView close = activity.closeButton(v -> dialog.dismiss());
        header.addView(close, new LinearLayout.LayoutParams(activity.dp(42), activity.dp(42)));
        shell.addView(header);

        TextView intro = versionText(
            share ? "Выберите формат, затем приложение или сервис для отправки." : "Выберите формат и папку в памяти телефона. Изменения дерева сохраняются автоматически.",
            11, Color.rgb(83, 94, 103), false);
        intro.setPadding(activity.dp(4), 0, activity.dp(4), activity.dp(6));
        shell.addView(intro);

        shell.addView(exportCaption("Резервная копия"));
        shell.addView(exportOption(
            "Family Tree DS (.ftree)",
            "Полная копия с фото и вложениями",
            () -> {
                dialog.dismiss();
                openExport(
                    MainActivity.REQ_EXPORT_FTREE,
                    TreePackageIO.MIME_TYPE,
                    "family-tree-" + dateStamp() + ".ftree");
            }));
        if (share) {
            shell.addView(exportOption("Совместимая отправка .ftree",
                "Тот же файл с фото и вложениями. Выберите, если нужного приложения нет в списке.",
                () -> {
                    dialog.dismiss();
                    shareCompatibleTreePackage();
                }));
        }
        shell.addView(exportOption("Family Tree DS (.ftree) — без медиа",
            "Карточки, связи и текстовые записи. Фотографии и вложения исключены.",
            () -> {
                dialog.dismiss();
                prepareTreeExport(TreePackageIO.withoutMedia(activity.state),
                    "family-tree-" + dateStamp() + "-without-media.ftree", share);
            }));

        shell.addView(exportCaption("Форматы экспорта"));
        LinearLayout advanced = new LinearLayout(activity);
        advanced.setOrientation(LinearLayout.VERTICAL);
        advanced.setPadding(activity.dp(10), activity.dp(10), activity.dp(10), activity.dp(3));
        advanced.setBackground(activity.panelBg(
            Color.rgb(243, 248, 248), activity.dp(12), Color.rgb(205, 226, 224)));
        advanced.addView(exportOption("JSON", "Структура дерева без фото и вложений", () -> {
            dialog.dismiss();
            openExport(MainActivity.REQ_EXPORT_JSON, "application/json", "family-tree-" + dateStamp() + ".json");
        }));
        advanced.addView(exportOption("GEDCOM", "Для других генеалогических программ", () -> {
            dialog.dismiss();
            openExport(MainActivity.REQ_EXPORT_GEDCOM, "text/plain", "family-tree-" + dateStamp() + ".ged");
        }));
        advanced.addView(exportOption("HTML", "Дерево с поиском и фото для просмотра в браузере", () -> {
            dialog.dismiss();
            openExport(MainActivity.REQ_EXPORT_HTML, "text/html", "family-tree-" + dateStamp() + ".html");
        }));
        advanced.addView(exportOption("XML", "Персоны, связи и фото карточек в формате Family Tree DS", () -> {
            dialog.dismiss();
            openExport(MainActivity.REQ_EXPORT_XML, "application/xml", "family-tree-" + dateStamp() + ".xml");
        }));
        advanced.addView(exportOption("PNG", "Изображение дерева с настройкой качества", () -> {
            dialog.dismiss(); showPngSettings();
        }));
        advanced.addView(exportOption("PDF", "Дерево целиком на странице или печать по листам", () -> {
            dialog.dismiss();
            showPdfSettings();
        }));
        shell.addView(advanced);

        ScrollView menuScroll = new ScrollView(activity);
        menuScroll.setFillViewport(true);
        menuScroll.addView(shell);
        dialog.setContentView(menuScroll);
        dialog.setCanceledOnTouchOutside(true);
        dialog.show();
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            int width = Math.min(
                activity.getResources().getDisplayMetrics().widthPixels - activity.dp(24),
                activity.dp(520));
            WindowManager.LayoutParams attrs = window.getAttributes();
            attrs.width = width;
            attrs.height = WindowManager.LayoutParams.WRAP_CONTENT;
            attrs.dimAmount = 0.32f;
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setAttributes(attrs);
        }
    }

    private TextView exportCaption(String value) {
        TextView caption = versionText(value, 11, Color.rgb(8, 122, 115), true);
        caption.setPadding(activity.dp(4), activity.dp(13), activity.dp(4), activity.dp(7));
        return caption;
    }

    private View exportOption(String title, String detail, Runnable action) {
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(activity.dp(10), activity.dp(9), activity.dp(10), activity.dp(9));
        row.setBackground(activity.panelBg(
            Color.WHITE,
            activity.dp(12),
            Color.rgb(217, 224, 229)));

        String badgeText = title.startsWith("Family") ? "FT" : title.replaceAll("[^A-Za-z]", "");
        if (badgeText.length() > 4) badgeText = badgeText.substring(0, 4);
        TextView badge = versionText(badgeText, badgeText.length() > 3 ? 9 : 11, AppThemePalette.primary(), true);
        badge.setGravity(Gravity.CENTER);
        badge.setBackground(activity.softIconBg(activity.dp(11)));
        row.addView(badge, new LinearLayout.LayoutParams(activity.dp(46), activity.dp(46)));

        LinearLayout copy = new LinearLayout(activity);
        copy.setOrientation(LinearLayout.VERTICAL);
        copy.setPadding(activity.dp(11), 0, activity.dp(8), 0);
        TextView name = versionText(title, 14, Color.rgb(28, 34, 38), true);
        TextView description = versionText(detail, 11, Color.rgb(83, 94, 103), false);
        copy.addView(name, new LinearLayout.LayoutParams(-1, -2));
        copy.addView(description, new LinearLayout.LayoutParams(-1, -2));
        row.addView(copy, new LinearLayout.LayoutParams(0, -2, 1));
        TextView arrow = versionText("›", 28, Color.rgb(8, 122, 115), false);
        arrow.setGravity(Gravity.CENTER);
        row.addView(arrow, new LinearLayout.LayoutParams(activity.dp(28), activity.dp(46)));
        row.setOnClickListener(v -> action.run());
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.setMargins(0, 0, 0, activity.dp(7));
        row.setLayoutParams(params);
        return row;
    }

    private void showPdfSettings() {
        Dialog dialog = settingsDialog("PDF для печати");
        pdfDialog = dialog;
        dialog.setOnDismissListener(ignored -> {
            if (pdfDialog == dialog) pdfDialog = null;
        });
        LinearLayout shell = settingsShell(dialog);
        if (shell == null) return;
        RewardWallet wallet = new RewardWallet(activity);
        pendingPdfFrame = wallet.selected(RewardCatalog.EXPORT_FRAMES);
        TextView summary = versionText("", 12, Color.rgb(55, 77, 82), false);
        summary.setPadding(activity.dp(12), activity.dp(10), activity.dp(12), activity.dp(10));
        summary.setBackground(activity.panelBg(
            Color.rgb(235, 248, 246), activity.dp(10), Color.rgb(183, 224, 217)));
        Runnable updatePdf = () -> {
            if (pendingPdfFit) summary.setText("1 страница · дерево целиком, без обрезки. Для большого дерева текст можно увеличить в PDF.");
            else {
                TreeDocumentRenderer renderer = new TreeDocumentRenderer(activity, activity.state, activity.store.mediaStore());
                RectF bounds = renderer.bounds();
                renderer.clear();
                float w = "A3".equals(pendingPdfPage) ? 842 : 595;
                float h = "A3".equals(pendingPdfPage) ? 1191 : 842;
                float scaleValue = 0.55f * pendingPdfScale / 100f;
                int cols = Math.max(1, (int) Math.ceil(bounds.width() * scaleValue / ((pendingPdfLandscape ? h : w) - 56)));
                int rows = Math.max(1, (int) Math.ceil(bounds.height() * scaleValue / ((pendingPdfLandscape ? w : h) - 74)));
                summary.setText(cols + " × " + rows + " листов · " + ((long) cols * rows) + " страниц");
            }
        };
        Button page = settingButton("Формат: " + pendingPdfPage);
        page.setOnClickListener(v -> {
            pendingPdfPage = "A4".equals(pendingPdfPage) ? "A3" : "A4";
            page.setText("Формат: " + pendingPdfPage);
            updatePdf.run();
        });
        Button orientation = settingButton(
            "Ориентация: " + (pendingPdfLandscape ? "альбомная" : "книжная"));
        orientation.setOnClickListener(v -> {
            pendingPdfLandscape = !pendingPdfLandscape;
            orientation.setText(
                "Ориентация: " + (pendingPdfLandscape ? "альбомная" : "книжная"));
            updatePdf.run();
        });
        Button scale = settingButton("Масштаб: " + pendingPdfScale + "%");
        scale.setOnClickListener(v -> {
            pendingPdfScale = pendingPdfScale >= 100 ? 25 : pendingPdfScale + 25;
            scale.setText("Масштаб: " + pendingPdfScale + "%");
            updatePdf.run();
        });
        scale.setVisibility(pendingPdfFit ? View.GONE : View.VISIBLE);
        Button fit = settingButton(pendingPdfFit ? "Размещение: целиком на странице" : "Размещение: по листам");
        fit.setOnClickListener(v -> {
            pendingPdfFit = !pendingPdfFit;
            fit.setText(pendingPdfFit ? "Размещение: целиком на странице" : "Размещение: по листам");
            scale.setVisibility(pendingPdfFit ? View.GONE : View.VISIBLE);
            updatePdf.run();
        });
        Button color = settingButton(
            "Режим: " + (pendingPdfMonochrome ? "экономичный" : "цветной"));
        color.setOnClickListener(v -> {
            pendingPdfMonochrome = !pendingPdfMonochrome;
            color.setText("Режим: " + (pendingPdfMonochrome ? "экономичный" : "цветной"));
        });
        shell.addView(exportCaption("Страница"));
        shell.addView(page);
        shell.addView(orientation);
        shell.addView(exportCaption("Размещение"));
        shell.addView(fit);
        shell.addView(scale);
        shell.addView(exportCaption("Оформление"));
        shell.addView(color);
        shell.addView(exportFrameButton(wallet, () -> pendingPdfFrame, value -> pendingPdfFrame = value, null));
        shell.addView(summary);
        updatePdf.run();
        Button save = activity.actionButton(shareExport ? "Отправить PDF" : "Сохранить PDF", v -> {
            dialog.dismiss();
            openExport(
                MainActivity.REQ_EXPORT_PDF,
                "application/pdf",
                "family-tree-" + dateStamp() + ".pdf");
        });
        save.setTextColor(Color.WHITE);
        save.setBackground(activity.tealGradientBg(activity.dp(11)));
        LinearLayout.LayoutParams saveParams = new LinearLayout.LayoutParams(-1, activity.dp(48));
        saveParams.setMargins(0, activity.dp(12), 0, 0);
        shell.addView(save, saveParams);
        dialog.show();
        configureSettingsDialog(dialog);
    }

    void showPngSettings() {
        if (pngDialog != null) pngDialog.dismiss();
        if (activity.state.people.isEmpty()) { activity.toast("Добавьте людей в дерево перед экспортом"); return; }
        TreeImageExport export = new TreeImageExport(activity);
        Dialog dialog = settingsDialog(shareExport ? "Отправить PNG" : "Сохранить PNG");
        LinearLayout shell = settingsShell(dialog);
        if (shell == null) { export.close(); return; }
        pngDialog = dialog;
        boolean landscape = activity.getResources().getConfiguration().orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
        LinearLayout workspace = new LinearLayout(activity);
        workspace.setOrientation(landscape ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        shell.addView(workspace, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout previewHost = new LinearLayout(activity);
        previewHost.setOrientation(LinearLayout.VERTICAL);
        LinearLayout areaRow = new LinearLayout(activity);
        areaRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView area = versionText("Всё дерево", 12, Color.rgb(83, 94, 103), false);
        area.setTag("png.area");
        areaRow.addView(area, new LinearLayout.LayoutParams(0, -2, 1));
        Button reset = activity.actionButton("Сбросить рамку", null);
        reset.setTag("png.reset");
        reset.setTextSize(11);
        reset.setTextColor(AppThemePalette.primary());
        reset.setBackgroundColor(Color.TRANSPARENT);
        reset.setPadding(activity.dp(8), activity.dp(8), activity.dp(8), activity.dp(8));
        areaRow.addView(reset, new LinearLayout.LayoutParams(-2, -2));
        previewHost.addView(areaRow, new LinearLayout.LayoutParams(-1, -2));
        ExportPreviewView preview = new ExportPreviewView(activity, export);
        preview.setTag("png.preview");
        int previewHeight = Math.min(activity.dp(240), Math.round(activity.getResources().getDisplayMetrics().heightPixels * 0.26f));
        previewHost.addView(preview, landscape ? new LinearLayout.LayoutParams(-1, 0, 1) : new LinearLayout.LayoutParams(-1, previewHeight));
        TextView hint = versionText("Потяните за угол рамки, чтобы выбрать область. Двумя пальцами — масштаб и перемещение.", 11, Color.rgb(101, 113, 122), false);
        hint.setVisibility(landscape ? View.GONE : View.VISIBLE);
        hint.setPadding(0, activity.dp(6), 0, activity.dp(10));
        previewHost.addView(hint, new LinearLayout.LayoutParams(-1, -2));
        workspace.addView(previewHost, landscape ? new LinearLayout.LayoutParams(0, -1, 1) : new LinearLayout.LayoutParams(-1, -2));
        ScrollView scroll = new ScrollView(activity);
        scroll.setTag("png.controls");
        scroll.setClipToPadding(false);
        scroll.setPadding(landscape ? activity.dp(16) : 0, 0, 0, activity.dp(8));
        LinearLayout controls = new LinearLayout(activity);
        controls.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(controls);
        workspace.addView(scroll, landscape ? new LinearLayout.LayoutParams(0, -1, 1) : new LinearLayout.LayoutParams(-1, 0, 1));

        TextView quality = versionText("", 13, Color.rgb(28, 34, 38), true);
        quality.setTag("png.detail");
        controls.addView(quality, new LinearLayout.LayoutParams(-1, -2));
        SeekBar qualitySlider = new SeekBar(activity);
        qualitySlider.setTag("png.detailSlider");
        qualitySlider.setMax(PNG_DETAIL_NAMES.length - 1);
        qualitySlider.setProgress(pendingPngQuality);
        qualitySlider.setContentDescription(activity.tr("Детализация PNG"));
        styleExportSlider(qualitySlider);
        controls.addView(qualitySlider, new LinearLayout.LayoutParams(-1, activity.dp(48)));
        TextView resolution = versionText("", 12, Color.rgb(83, 94, 103), false);
        resolution.setTag("png.result");
        resolution.setPadding(0, 0, 0, activity.dp(12));
        controls.addView(resolution, new LinearLayout.LayoutParams(-1, -2));
        Button save = activity.actionButton("Сохранить PNG", null);
        save.setTag("png.save");
        save.setTextColor(Color.WHITE);
        save.setTextSize(14);
        save.setPadding(activity.dp(12), activity.dp(10), activity.dp(12), activity.dp(10));
        save.setBackground(activity.tealGradientBg(activity.dp(11)));
        shell.addView(save, new LinearLayout.LayoutParams(-1, -2));
        Runnable update = () -> {
            int q = pendingPngQuality;
            ExportLayout layout = export.layout(PNG_QUALITY_SCALES[q], PNG_QUALITY_MAX_PIXELS[q]);
            int partCount = layout.columns * layout.rows;
            boolean split = partCount > 1;
            ExportLayout requested = new ExportLayout(export.crop.width(), export.crop.height(),
                PNG_QUALITY_SCALES[q], PNG_QUALITY_MAX_PIXELS[q], export.verticalCuts, export.horizontalCuts);
            boolean memoryLimited = requested.width > layout.width || requested.height > layout.height;
            quality.setText(activity.tr("Детализация") + " · " + activity.tr(PNG_DETAIL_NAMES[q]));
            String result = formatPixels(layout.width) + " × " + formatPixels(layout.height) + " px\n"
                + (split ? String.format(Locale.getDefault(), activity.tr("%d файлов PNG · ZIP"), partCount) : activity.tr("Один PNG"))
                + " · ≈ " + formatBytes(estimatePngBytes(layout, export, split));
            if (memoryLimited) result += "\n" + String.format(Locale.getDefault(), activity.tr("Защита памяти: до %s Мп на часть"), formatMegapixels(export.safePixelsPerBitmap));
            LocalizedViews.setRaw(resolution, result);
            boolean original = export.isDefaultCrop();
            area.setText(original ? "Всё дерево" : "Выбрана часть дерева");
            reset.setEnabled(!original);
            reset.setAlpha(original ? 0.4f : 1f);
            save.setText(split ? (shareExport ? "Отправить ZIP" : "Сохранить ZIP") : (shareExport ? "Отправить PNG" : "Сохранить PNG"));
            preview.invalidate();
        };
        Runnable refresh = () -> {
            try {
                preview.refresh(PNG_QUALITY_SCALES[pendingPngQuality], PNG_QUALITY_MAX_PIXELS[pendingPngQuality]);
                save.setEnabled(true); update.run();
            } catch (RuntimeException | OutOfMemoryError error) {
                save.setEnabled(false); activity.toast("Не удалось обновить предпросмотр. Уменьшите объём дерева.");
                DiagnosticsLogger.handled(activity, "export.preview", error);
            }
        };
        preview.setOnCropChanged(update);
        preview.setOnError(error -> { save.setEnabled(false); activity.toast("Не удалось обновить предпросмотр"); });
        reset.setOnClickListener(v -> { export.resetCrop(); preview.resetView(); update.run(); });
        qualitySlider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar bar, int progress, boolean user) {
                pendingPngQuality = progress; update.run();
                preview.removeCallbacks(refresh); preview.postDelayed(refresh, 120);
            }
            public void onStartTrackingTouch(SeekBar bar) {}
            public void onStopTrackingTouch(SeekBar bar) {}
        });

        LinearLayout appearance = exportSection(controls, "Оформление");
        RewardWallet wallet = new RewardWallet(activity);
        appearance.addView(exportStyleStrip("Фон", backgroundChoices(wallet), () -> export.background, value -> export.background = value, refresh));
        appearance.addView(exportStyleStrip("Декоративная рамка", frameChoices(wallet), () -> export.frame, value -> export.frame = value, refresh));
        appearance.addView(exportToggle("Сетка", export.grid, value -> { export.grid = value; refresh.run(); }));
        appearance.addView(exportToggle("Линии поколений", export.generations, value -> { export.generations = value; refresh.run(); }));
        appearance.addView(exportToggle("Компактные карточки", export.compact, value -> { export.compact = value; refresh.run(); }));
        appearance.addView(exportToggle("Ровные линии", export.straight, value -> { export.straight = value; refresh.run(); }));
        appearance.addView(exportToggle("Детали карточек", export.details, value -> { export.details = value; refresh.run(); }));
        LinearLayout typography = exportSection(controls, "Размер текста");
        TextView font = versionText("", 13, Color.rgb(28, 34, 38), false);
        Runnable fontLabel = () -> LocalizedViews.setRaw(font, activity.tr("Текст на карточках") + " · " + Math.round(export.fontScale * 100) + "%");
        fontLabel.run(); typography.addView(font);
        SeekBar fontSlider = new SeekBar(activity);
        fontSlider.setTag("png.fontSlider");
        fontSlider.setMax(PNG_FONT_SCALES.length - 1); fontSlider.setProgress(nearestFontScaleIndex(export.fontScale));
        fontSlider.setContentDescription(activity.tr("Размер шрифта от 92 до 110 процентов"));
        styleExportSlider(fontSlider);
        typography.addView(fontSlider, new LinearLayout.LayoutParams(-1, activity.dp(48)));
        fontSlider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar bar, int progress, boolean user) {
                export.fontScale = PNG_FONT_SCALES[progress]; fontLabel.run();
                preview.removeCallbacks(refresh); preview.postDelayed(refresh, 120);
            }
            public void onStartTrackingTouch(SeekBar bar) {}
            public void onStopTrackingTouch(SeekBar bar) {}
        });
        LinearLayout parts = exportSection(controls, "Разделить на части");
        parts.addView(exportCounter("Столбцы", 6, () -> export.verticalCuts + 1, value -> { export.verticalCuts = value - 1; update.run(); }));
        parts.addView(exportCounter("Строки", 4, () -> export.horizontalCuts + 1, value -> { export.horizontalCuts = value - 1; update.run(); }));

        boolean[] saving = {false};
        save.setOnClickListener(v -> {
            preview.removeCallbacks(refresh);
            export.apply();
            if (pendingImageExport != null) pendingImageExport.close();
            pendingImageExport = export;
            boolean split = export.verticalCuts + export.horizontalCuts > 0;
            try {
                openExport(split ? MainActivity.REQ_EXPORT_TILES : MainActivity.REQ_EXPORT_PNG,
                    split ? "application/zip" : "image/png", "family-tree-" + dateStamp() + (split ? ".zip" : ".png"));
                saving[0] = true; dialog.dismiss();
            } catch (RuntimeException error) { pendingImageExport = null; activity.toast("Не удалось открыть выбор файла"); }
        });
        dialog.setOnDismissListener(ignored -> {
            if (pngDialog == dialog) pngDialog = null;
            preview.removeCallbacks(refresh); preview.release();
            if (!saving[0]) export.close();
        });
        dialog.show(); configureSettingsDialog(dialog);
        android.graphics.Rect available = new android.graphics.Rect();
        activity.getWindow().getDecorView().getWindowVisibleDisplayFrame(available);
        if (dialog.getWindow() != null) dialog.getWindow().setLayout(
            Math.min(activity.getResources().getDisplayMetrics().widthPixels - activity.dp(12), activity.dp(820)),
            Math.max(1, available.height() - activity.dp(24)));
        preview.post(refresh);
    }

    private LinearLayout exportSection(LinearLayout parent, String title) {
        LinearLayout section = new LinearLayout(activity); section.setOrientation(LinearLayout.VERTICAL);
        TextView header = versionText(activity.tr(title) + "  +", 13, Color.rgb(28, 34, 38), true);
        header.setTag("png.section." + title); header.setMinHeight(activity.dp(52));
        header.setGravity(Gravity.CENTER_VERTICAL); header.setPadding(0, activity.dp(10), 0, activity.dp(10));
        header.setFocusable(true); header.setClickable(true);
        LinearLayout body = new LinearLayout(activity); body.setOrientation(LinearLayout.VERTICAL); body.setVisibility(View.GONE);
        header.setOnClickListener(v -> {
            boolean open = body.getVisibility() != View.VISIBLE; body.setVisibility(open ? View.VISIBLE : View.GONE);
            header.setText(activity.tr(title) + (open ? "  −" : "  +"));
        });
        View divider = new View(activity); divider.setBackgroundColor(AppThemePalette.stroke(Color.rgb(217, 224, 229)));
        section.addView(divider, new LinearLayout.LayoutParams(-1, activity.dp(1)));
        section.addView(header, new LinearLayout.LayoutParams(-1, -2)); section.addView(body, new LinearLayout.LayoutParams(-1, -2));
        parent.addView(section, new LinearLayout.LayoutParams(-1, -2));
        return body;
    }

    private View exportCounter(String label, int maximum, java.util.function.Supplier<Integer> value, java.util.function.Consumer<Integer> changed) {
        LinearLayout row = new LinearLayout(activity); row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(versionText(label, 13, Color.rgb(28, 34, 38), false), new LinearLayout.LayoutParams(0, -2, 1));
        Button minus = activity.actionButton("−", null), plus = activity.actionButton("+", null);
        minus.setTag("png.counter." + label + ".minus");
        plus.setTag("png.counter." + label + ".plus");
        minus.setContentDescription(activity.tr("Уменьшить") + ": " + activity.tr(label));
        plus.setContentDescription(activity.tr("Увеличить") + ": " + activity.tr(label));
        TextView number = versionText(String.valueOf(value.get()), 14, Color.rgb(28, 34, 38), true); number.setGravity(Gravity.CENTER);
        Runnable update = () -> { number.setText(String.valueOf(value.get())); minus.setEnabled(value.get() > 1); plus.setEnabled(value.get() < maximum); };
        minus.setOnClickListener(v -> { changed.accept(Math.max(1, value.get() - 1)); update.run(); });
        plus.setOnClickListener(v -> { changed.accept(Math.min(maximum, value.get() + 1)); update.run(); });
        row.addView(minus, new LinearLayout.LayoutParams(activity.dp(44), activity.dp(48)));
        row.addView(number, new LinearLayout.LayoutParams(activity.dp(32), -2));
        row.addView(plus, new LinearLayout.LayoutParams(activity.dp(44), activity.dp(48)));
        update.run(); return row;
    }


    private List<ExportStyleChoice> backgroundChoices(RewardWallet wallet) {
        List<ExportStyleChoice> choices = new ArrayList<>();
        choices.add(new ExportStyleChoice("white", "Белый", 0, true));
        choices.add(new ExportStyleChoice(
            RewardCatalog.STANDARD, "Стандартное полотно", 0, true));
        for (RewardCatalog.Item item : RewardCatalog.itemsFor(RewardCatalog.CANVAS_BACKGROUNDS)) {
            choices.add(new ExportStyleChoice(item.id, item.title, item.price, wallet.owns(item.id)));
        }
        return choices;
    }

    private List<ExportStyleChoice> frameChoices(RewardWallet wallet) {
        List<ExportStyleChoice> choices = new ArrayList<>();
        choices.add(new ExportStyleChoice(RewardCatalog.STANDARD, "Без рамки", 0, true));
        for (RewardCatalog.Item item : RewardCatalog.itemsFor(RewardCatalog.EXPORT_FRAMES)) {
            choices.add(new ExportStyleChoice(item.id, item.title, item.price, wallet.owns(item.id)));
        }
        return choices;
    }

    private View exportStyleStrip(
        String title,
        List<ExportStyleChoice> choices,
        java.util.function.Supplier<String> selected,
        java.util.function.Consumer<String> changed,
        Runnable refreshed
    ) {
        LinearLayout row = new LinearLayout(activity);
        row.setTag("png.style." + title);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, activity.dp(8), 0, activity.dp(8));
        row.setMinimumHeight(activity.dp(52));
        row.setFocusable(true);
        TextView label = versionText(title, 13, Color.rgb(28, 34, 38), false);
        TextView value = versionText("", 12, Color.rgb(83, 94, 103), false);
        value.setGravity(Gravity.RIGHT | Gravity.CENTER_VERTICAL);
        value.setMaxLines(2); value.setEllipsize(android.text.TextUtils.TruncateAt.END);
        Runnable update = () -> {
            for (ExportStyleChoice choice : choices) if (choice.id.equals(selected.get())) {
                value.setText(choice.title); break;
            }
        };
        update.run();
        row.addView(label, new LinearLayout.LayoutParams(0, -2, 1));
        row.addView(value, new LinearLayout.LayoutParams(0, -2, 1));
        TextView arrow = versionText("›", 20, Color.rgb(83, 94, 103), false);
        arrow.setGravity(Gravity.RIGHT | Gravity.CENTER_VERTICAL);
        row.addView(arrow, new LinearLayout.LayoutParams(activity.dp(24), -2));
        row.setOnClickListener(v -> {
            AppDialog picker = AppDialog.create(activity, R.drawable.ic_menu_image, title);
            for (ExportStyleChoice choice : choices) {
                String description = choice.id.equals(selected.get()) ? "Выбрано"
                    : choice.owned ? "" : activity.tr("Открыть в Мастерской");
                picker.choice(R.drawable.ic_menu_image, choice.title, description, () -> {
                    if (!choice.owned) { showWorkshopUnlockPrompt(choice.title, choice.price); return; }
                    changed.accept(choice.id); update.run();
                    if (refreshed != null) refreshed.run();
                });
            }
            picker.action("Отмена", false, null).show();
        });
        return row;
    }


    private void showWorkshopUnlockPrompt(String title, int price) {
        Dialog dialog = settingsDialog("Оформление закрыто");
        LinearLayout shell = settingsShell(dialog);
        if (shell == null) return;
        LinearLayout message = new LinearLayout(activity);
        message.setOrientation(LinearLayout.VERTICAL);
        message.setGravity(Gravity.CENTER);
        message.setPadding(activity.dp(18), activity.dp(16), activity.dp(18), activity.dp(16));
        message.setBackground(activity.softAccentGradientBg(activity.dp(16)));
        LinearLayout titleRow = new LinearLayout(activity);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER);
        ImageView lock = new ImageView(activity);
        lock.setImageResource(R.drawable.ic_menu_lock);
        lock.setColorFilter(AppThemePalette.text(Color.rgb(122, 66, 158)));
        lock.setPadding(activity.dp(6), activity.dp(6), activity.dp(6), activity.dp(6));
        titleRow.addView(lock, new LinearLayout.LayoutParams(activity.dp(34), activity.dp(34)));
        TextView name = versionText("«" + title + "»", 16, Color.rgb(48, 35, 70), true);
        name.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams nameParams = new LinearLayout.LayoutParams(-2, activity.dp(34));
        nameParams.setMargins(activity.dp(6), 0, 0, 0);
        titleRow.addView(name, nameParams);
        message.addView(titleRow, new LinearLayout.LayoutParams(-1, activity.dp(38)));
        TextView explanation = versionText(
            "Эта рамка доступна в Мастерской за " + price + " жетонов.",
            12, Color.rgb(83, 72, 101), false);
        explanation.setGravity(Gravity.CENTER);
        explanation.setPadding(activity.dp(4), 0, activity.dp(4), 0);
        message.addView(explanation, new LinearLayout.LayoutParams(-1, activity.dp(42)));
        LinearLayout.LayoutParams messageParams = new LinearLayout.LayoutParams(-1, activity.dp(104));
        messageParams.setMargins(0, activity.dp(6), 0, activity.dp(12));
        shell.addView(message, messageParams);

        LinearLayout actions = new LinearLayout(activity);
        Button later = activity.actionButton("Позже", v -> dialog.dismiss());
        LinearLayout.LayoutParams laterParams = new LinearLayout.LayoutParams(0, activity.dp(48), 1);
        laterParams.setMargins(0, 0, activity.dp(5), 0);
        actions.addView(later, laterParams);
        Button workshop = activity.actionButton("В мастерскую", v -> {
            dialog.dismiss();
            if (pngDialog != null) pngDialog.dismiss();
            activity.openWorkshop();
        });
        workshop.setTextColor(Color.WHITE);
        workshop.setBackground(activity.tealGradientBg(activity.dp(12)));
        LinearLayout.LayoutParams workshopParams = new LinearLayout.LayoutParams(0, activity.dp(48), 1.25f);
        workshopParams.setMargins(activity.dp(5), 0, 0, 0);
        actions.addView(workshop, workshopParams);
        shell.addView(actions, new LinearLayout.LayoutParams(-1, activity.dp(48)));
        dialog.show();
        configureSettingsDialog(dialog);
    }

    private void styleExportSlider(SeekBar slider) {
        slider.setPadding(activity.dp(18), activity.dp(7), activity.dp(18), activity.dp(7));
        slider.setSplitTrack(false);
        GradientDrawable track = new GradientDrawable();
        track.setColor(AppThemePalette.surface(Color.rgb(221, 235, 234)));
        track.setCornerRadius(activity.dp(99));
        track.setSize(-1, activity.dp(4));
        GradientDrawable progress = new GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            new int[]{Color.rgb(8, 132, 122), Color.rgb(91, 70, 194)});
        progress.setCornerRadius(activity.dp(99));
        progress.setSize(-1, activity.dp(4));
        LayerDrawable drawable = new LayerDrawable(new Drawable[]{
            track,
            new ClipDrawable(progress, Gravity.LEFT, ClipDrawable.HORIZONTAL),
            new MagnetDotsDrawable()
        });
        drawable.setId(0, android.R.id.background);
        drawable.setId(1, android.R.id.progress);
        drawable.setLayerGravity(0, Gravity.CENTER_VERTICAL);
        drawable.setLayerGravity(1, Gravity.CENTER_VERTICAL);
        drawable.setLayerGravity(2, Gravity.CENTER_VERTICAL);
        drawable.setLayerHeight(0, activity.dp(4));
        drawable.setLayerHeight(1, activity.dp(4));
        drawable.setLayerHeight(2, activity.dp(18));
        slider.setProgressDrawable(drawable);
        GradientDrawable thumb = new GradientDrawable();
        thumb.setShape(GradientDrawable.OVAL);
        thumb.setColor(Color.WHITE);
        thumb.setStroke(activity.dp(2), Color.rgb(8, 132, 122));
        thumb.setSize(activity.dp(22), activity.dp(22));
        slider.setThumb(thumb);
        slider.setThumbOffset(activity.dp(11));
    }

    private FrameLayout magnetSlider(SeekBar slider) {
        FrameLayout frame = new FrameLayout(activity);
        frame.addView(slider, new FrameLayout.LayoutParams(-1, -1));
        return frame;
    }

    private final class MagnetDotsDrawable extends Drawable {
        private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        @Override public void draw(Canvas canvas) {
            android.graphics.Rect bounds = getBounds();
            float radius = activity.dp(3);
            float left = bounds.left + radius;
            float width = Math.max(1f, bounds.width() - radius * 2f);
            float y = bounds.exactCenterY();
            for (int i = 0; i < 5; i++) {
                float x = left + width * i / 4f;
                dotPaint.setStyle(Paint.Style.FILL);
                dotPaint.setColor(Color.rgb(250, 252, 253));
                canvas.drawCircle(x, y, radius, dotPaint);
                dotPaint.setStyle(Paint.Style.STROKE);
                dotPaint.setStrokeWidth(activity.dp(1));
                dotPaint.setColor(Color.rgb(91, 70, 194));
                canvas.drawCircle(x, y, radius, dotPaint);
            }
        }

        @Override public void setAlpha(int alpha) { dotPaint.setAlpha(alpha); }
        @Override public void setColorFilter(android.graphics.ColorFilter colorFilter) {
            dotPaint.setColorFilter(colorFilter);
        }
        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
    }

    private static int nearestFontScaleIndex(float scale) {
        int nearest = 0;
        float distance = Float.MAX_VALUE;
        for (int i = 0; i < PNG_FONT_SCALES.length; i++) {
            float next = Math.abs(PNG_FONT_SCALES[i] - scale);
            if (next < distance) { nearest = i; distance = next; }
        }
        return nearest;
    }

    private static boolean sameRect(RectF first, RectF second) {
        return Math.abs(first.left - second.left) < 0.5f
            && Math.abs(first.top - second.top) < 0.5f
            && Math.abs(first.right - second.right) < 0.5f
            && Math.abs(first.bottom - second.bottom) < 0.5f;
    }

    private static long estimatePngBytes(ExportLayout layout, TreeImageExport export, boolean split) {
        long pixels = Math.max(1L, (long) layout.width * layout.height);
        double bytesPerPixel = 0.42d;
        if (!"white".equals(export.background)) bytesPerPixel += 0.22d;
        if (export.grid) bytesPerPixel += 0.10d;
        if (!RewardCatalog.STANDARD.equals(export.frame)) bytesPerPixel += 0.12d;
        if (export.details) bytesPerPixel += 0.08d;
        long estimate = Math.max(16_384L, (long) (pixels * bytesPerPixel));
        return split ? Math.round(estimate * 1.04d) : estimate;
    }

    private String formatBytes(long bytes) {
        if (bytes < 1024L * 1024L) return Math.max(1L, bytes / 1024L) + (AppLanguage.isEnglish(activity) ? " KB" : " КБ");
        return String.format(Locale.US, AppLanguage.isEnglish(activity) ? "%.1f MB" : "%.1f МБ", bytes / (1024d * 1024d));
    }

    private static String formatMegapixels(long pixels) {
        return String.format(Locale.US, "%.1f", pixels / 1_000_000d);
    }

    private View exportToggle(String title, boolean checked,
                              java.util.function.Consumer<Boolean> changed) {
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(activity.dp(10), activity.dp(3), activity.dp(5), activity.dp(3));
        row.setBackground(activity.panelBg(
            checked ? Color.rgb(239, 249, 248) : Color.WHITE,
            activity.dp(13),
            checked ? Color.rgb(176, 221, 216) : Color.rgb(220, 230, 231)));
        TextView label = versionText(
            AppLanguage.text(activity, title), 11, Color.rgb(28, 34, 38), true);
        label.setMaxLines(2);
        label.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
        label.setPadding(0, activity.dp(8), activity.dp(8), activity.dp(8));
        row.addView(label, new LinearLayout.LayoutParams(0, -2, 1));
        android.widget.Switch toggle = new android.widget.Switch(activity);
        toggle.setContentDescription(AppLanguage.text(activity, title));
        toggle.setChecked(checked);
        toggle.setShowText(false);
        toggle.setOnCheckedChangeListener((button, value) -> {
            row.setBackground(activity.panelBg(
                value ? Color.rgb(239, 249, 248) : Color.WHITE,
                activity.dp(13),
                value ? Color.rgb(176, 221, 216) : Color.rgb(220, 230, 231)));
            changed.accept(value);
        });
        row.addView(toggle, new LinearLayout.LayoutParams(activity.dp(50), activity.dp(48)));
        row.setMinimumHeight(activity.dp(52));
        row.setOnClickListener(v -> toggle.setChecked(!toggle.isChecked()));
        return row;
    }

    private Button exportFrameButton(
        RewardWallet wallet,
        java.util.function.Supplier<String> selected,
        java.util.function.Consumer<String> changed,
        Runnable refreshed
    ) {
        List<ExportStyleChoice> choices = frameChoices(wallet);
        String currentName = "Без рамки";
        for (ExportStyleChoice choice : choices) {
            if (choice.id.equals(selected.get())) { currentName = choice.title; break; }
        }
        Button button = settingButton("Рамка: " + currentName);
        button.setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_menu_frame, 0, 0, 0);
        button.setCompoundDrawablePadding(activity.dp(8));
        button.setOnClickListener(v -> showPdfFramePicker(choices, selected, changed, refreshed, button));
        return button;
    }

    private void showPdfFramePicker(
        List<ExportStyleChoice> choices,
        java.util.function.Supplier<String> selected,
        java.util.function.Consumer<String> changed,
        Runnable refreshed,
        Button sourceButton
    ) {
        Dialog dialog = settingsDialog("Рамка PDF");
        LinearLayout shell = settingsShell(dialog);
        if (shell == null) return;

        TextView intro = versionText(
            "Выберите оформление границ страницы. Закрытые варианты можно открыть в Мастерской.",
            12, Color.rgb(83, 72, 101), false);
        intro.setGravity(Gravity.CENTER_VERTICAL);
        intro.setPadding(activity.dp(14), activity.dp(10), activity.dp(14), activity.dp(10));
        intro.setBackground(activity.softAccentGradientBg(activity.dp(14)));
        LinearLayout.LayoutParams introParams = new LinearLayout.LayoutParams(-1, activity.dp(64));
        introParams.setMargins(0, activity.dp(4), 0, activity.dp(10));
        shell.addView(intro, introParams);

        ScrollView scroll = new ScrollView(activity);
        LinearLayout list = new LinearLayout(activity);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(0, 0, 0, activity.dp(4));
        for (ExportStyleChoice choice : choices) {
            boolean current = choice.id.equals(selected.get());
            LinearLayout row = new LinearLayout(activity);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(activity.dp(10), activity.dp(7), activity.dp(10), activity.dp(7));
            row.setBackground(activity.panelBg(
                current ? Color.rgb(241, 234, 250) : Color.WHITE,
                activity.dp(14),
                current ? Color.rgb(154, 112, 190) : Color.rgb(219, 225, 230)));

            ImageView icon = new ImageView(activity);
            icon.setImageResource(exportFrameIcon(choice.id));
            icon.setColorFilter(AppThemePalette.text(current ? Color.rgb(102, 55, 142) : Color.rgb(91, 70, 194)));
            icon.setPadding(activity.dp(9), activity.dp(9), activity.dp(9), activity.dp(9));
            icon.setBackground(activity.panelBg(
                current ? Color.rgb(226, 211, 241) : Color.rgb(244, 239, 250),
                activity.dp(12), Color.TRANSPARENT));
            row.addView(icon, new LinearLayout.LayoutParams(activity.dp(46), activity.dp(46)));

            LinearLayout copy = new LinearLayout(activity);
            copy.setOrientation(LinearLayout.VERTICAL);
            copy.setGravity(Gravity.CENTER_VERTICAL);
            copy.setPadding(activity.dp(12), 0, activity.dp(8), 0);
            TextView name = versionText(choice.title, 13, Color.rgb(37, 39, 47), true);
            copy.addView(name, new LinearLayout.LayoutParams(-1, activity.dp(24)));
            TextView state = versionText(
                current ? "Выбрано" : choice.owned ? "Нажмите, чтобы выбрать" : "Закрыто · " + choice.price + " жет.",
                10,
                current ? Color.rgb(102, 55, 142) : choice.owned
                    ? Color.rgb(83, 94, 103) : Color.rgb(143, 78, 126),
                current);
            copy.addView(state, new LinearLayout.LayoutParams(-1, activity.dp(21)));
            row.addView(copy, new LinearLayout.LayoutParams(0, activity.dp(48), 1));

            TextView mark = versionText(current ? "✓" : choice.owned ? "›" : "🔒", 18,
                current ? Color.rgb(102, 55, 142) : Color.rgb(112, 122, 129), true);
            mark.setGravity(Gravity.CENTER);
            row.addView(mark, new LinearLayout.LayoutParams(activity.dp(34), activity.dp(46)));
            row.setContentDescription(choice.title + ". " + state.getText());
            row.setOnClickListener(v -> {
                if (!choice.owned) {
                    showWorkshopUnlockPrompt(choice.title, choice.price);
                    return;
                }
                changed.accept(choice.id);
                sourceButton.setText("Рамка: " + choice.title);
                dialog.dismiss();
                if (refreshed != null) refreshed.run();
            });
            LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(-1, activity.dp(68));
            rowParams.setMargins(0, 0, 0, activity.dp(8));
            list.addView(row, rowParams);
        }
        scroll.addView(list);
        int listHeight = Math.max(
            activity.dp(190),
            Math.min(activity.dp(320),
                activity.getResources().getDisplayMetrics().heightPixels - activity.dp(250)));
        shell.addView(scroll, new LinearLayout.LayoutParams(-1, listHeight));
        dialog.show();
        configureSettingsDialog(dialog);
    }

    private int exportFrameIcon(String id) {
        if (id.contains("fire")) return R.drawable.ic_menu_fire;
        if (id.contains("botanical")) return R.drawable.ic_menu_leaf;
        return R.drawable.ic_menu_frame;
    }

    private static String formatPixels(int value) {
        return String.format(Locale.US, "%,d", Math.max(0, value)).replace(',', ' ');
    }

    private Dialog settingsDialog(String titleValue) {
        Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout shell = new LinearLayout(activity);
        shell.setOrientation(LinearLayout.VERTICAL);
        shell.setPadding(activity.dp(16), activity.dp(14), activity.dp(16), activity.dp(16));
        shell.setBackground(activity.panelBg(
            Color.rgb(250, 252, 253),
            activity.dp(18),
            Color.argb(56, 63, 82, 94)));
        LinearLayout header = new LinearLayout(activity);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(
            versionText(titleValue, 19, Color.rgb(28, 34, 38), true),
            new LinearLayout.LayoutParams(0, -2, 1));
        header.addView(
            activity.closeButton(v -> dialog.dismiss()),
            new LinearLayout.LayoutParams(activity.dp(42), activity.dp(42)));
        shell.addView(header);
        dialog.setContentView(shell);
        dialog.setCanceledOnTouchOutside(true);
        return dialog;
    }

    private LinearLayout settingsShell(Dialog dialog) {
        View content = dialog.findViewById(android.R.id.content);
        if (!(content instanceof ViewGroup)) return null;
        ViewGroup group = (ViewGroup) content;
        return group.getChildCount() > 0 && group.getChildAt(0) instanceof LinearLayout
            ? (LinearLayout) group.getChildAt(0)
            : null;
    }

    private Button settingButton(String value) {
        Button button = activity.actionButton(value, null);
        button.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
        button.setTextColor(Color.rgb(28, 92, 88));
        button.setBackground(activity.panelBg(
            Color.WHITE, activity.dp(10), Color.rgb(199, 220, 222)));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.setMargins(0, 0, 0, activity.dp(7));
        button.setLayoutParams(params);
        return button;
    }

    private void configureSettingsDialog(Dialog dialog) {
        Window window = dialog.getWindow();
        if (window == null) return;
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        int width = Math.min(
            activity.getResources().getDisplayMetrics().widthPixels - activity.dp(24),
            activity.dp(500));
        WindowManager.LayoutParams attrs = window.getAttributes();
        attrs.width = width;
        attrs.height = WindowManager.LayoutParams.WRAP_CONTENT;
        attrs.dimAmount = 0.32f;
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        window.setAttributes(attrs);
    }

    void openVersions() {
        List<TreeStore.StoredVersion> versions = activity.store.listVersions();
        Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout shell = new LinearLayout(activity);
        shell.setOrientation(LinearLayout.VERTICAL);
        shell.setPadding(activity.dp(16), activity.dp(14), activity.dp(16), activity.dp(16));
        shell.setBackground(activity.panelBg(Color.rgb(250, 252, 253), activity.dp(18), Color.argb(56, 63, 82, 94)));

        LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout heading = new LinearLayout(activity);
        heading.setOrientation(LinearLayout.VERTICAL);
        TextView title = versionText("Сохранённые версии", 20, Color.rgb(28, 34, 38), true);
        TextView subtitle = versionText("Локальные снимки и защищённые версии", 11, Color.rgb(101, 113, 122), false);
        heading.addView(title);
        heading.addView(subtitle);
        header.addView(heading, new LinearLayout.LayoutParams(0, activity.dp(52), 1));

        TextView close = activity.closeButton(v -> dialog.dismiss());
        header.addView(close, new LinearLayout.LayoutParams(activity.dp(42), activity.dp(42)));
        shell.addView(header);

        ScrollView scroll = new ScrollView(activity);
        LinearLayout list = new LinearLayout(activity);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(0, activity.dp(10), 0, 0);
        scroll.addView(list);

        if (versions.isEmpty()) {
            TextView empty = versionText(
                "Сохранённых версий пока нет.\nОни создаются автоматически при изменениях дерева.",
                13,
                Color.rgb(83, 94, 103),
                false);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(activity.dp(12), activity.dp(28), activity.dp(12), activity.dp(28));
            empty.setBackground(activity.panelBg(Color.WHITE, activity.dp(10), Color.rgb(217, 224, 229)));
            list.addView(empty, new LinearLayout.LayoutParams(-1, -2));
        } else {
            for (TreeStore.StoredVersion version : versions) {
                View row = versionRow(version, () -> confirmRestore(dialog, version));
                LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(-1, -2);
                rowParams.setMargins(0, 0, 0, activity.dp(8));
                list.addView(row, rowParams);
            }
        }

        shell.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        TextView hint = versionText(
            "Восстановление заменит текущее состояние. Сразу после него действие можно отменить.",
            10,
            Color.rgb(101, 113, 122),
            false);
        hint.setPadding(activity.dp(2), activity.dp(10), activity.dp(2), 0);
        shell.addView(hint);

        dialog.setContentView(shell);
        dialog.setCanceledOnTouchOutside(true);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            int width = Math.min(activity.getResources().getDisplayMetrics().widthPixels - activity.dp(24), activity.dp(520));
            int height = Math.min(activity.getResources().getDisplayMetrics().heightPixels - activity.dp(72), activity.dp(620));
            shell.setMinimumWidth(width);
            WindowManager.LayoutParams attrs = window.getAttributes();
            attrs.width = width;
            attrs.dimAmount = 0.32f;
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setAttributes(attrs);
            DialogSizing.wrapUpTo(dialog, shell, scroll, height);
        }
        dialog.show();
    }

    private View versionRow(TreeStore.StoredVersion version, Runnable restore) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(activity.dp(12), activity.dp(10), activity.dp(8), activity.dp(10));
        row.setBackground(activity.panelBg(Color.WHITE, activity.dp(10), Color.rgb(217, 224, 229)));

        LinearLayout text = new LinearLayout(activity);
        text.setOrientation(LinearLayout.VERTICAL);
        TextView date = versionText(versionDate(version.savedAt), 14, Color.rgb(28, 34, 38), true);
        String counts = version.peopleCount < 0 || version.linkCount < 0
            ? "Локальная резервная копия"
            : RussianWordForms.peopleAndLinks(
                AppLanguage.isEnglish(activity), version.peopleCount, version.linkCount);
        TextView details = versionText(counts, 11, Color.rgb(83, 94, 103), false);
        text.addView(date);
        text.addView(details);
        if (!version.actionLabel.isEmpty()) {
            TextView action = versionText(version.actionLabel, 10, Color.rgb(8, 122, 115), false);
            action.setSingleLine(true);
            text.addView(action);
        }
        row.addView(text, new LinearLayout.LayoutParams(0, -2, 1));

        Button restoreButton = activity.actionButton("Восстановить", v -> restore.run());
        restoreButton.setTextColor(Color.rgb(8, 122, 115));
        restoreButton.setBackground(activity.panelBg(Color.rgb(232, 248, 246), activity.dp(8), Color.argb(72, 24, 169, 153)));
        row.addView(restoreButton, new LinearLayout.LayoutParams(activity.dp(104), activity.dp(42)));
        row.setOnClickListener(v -> restore.run());
        row.setClickable(true);
        return row;
    }

    private void confirmRestore(Dialog versionsDialog, TreeStore.StoredVersion version) {
        activity.showStyledConfirmation(
            R.drawable.ic_menu_undo,
            "Восстановить версию?",
            versionDate(version.savedAt) + "\n"
                + (version.peopleCount < 0 || version.linkCount < 0
                    ? "Локальная резервная копия"
                    : RussianWordForms.peopleAndLinks(
                        AppLanguage.isEnglish(activity), version.peopleCount, version.linkCount)),
            "Восстановить",
            false,
            () -> restoreVersion(versionsDialog, version));
    }

    private void restoreVersion(Dialog versionsDialog, TreeStore.StoredVersion version) {
        if (!activity.store.recoveryRequired() && !activity.canReplaceLocalTree()) return;
        long revision = activity.requestedSaveRevision();
        TreeState target = activity.state;
        versionsDialog.dismiss();
        activity.toast("Загрузка версии…");
        new Thread(RuStoreReviewPrompter.operation(() -> {
            try {
                TreeState restored = activity.store.loadVersion(version);
                activity.runOnUiThread(() -> {
                    if (target != activity.state || revision != activity.requestedSaveRevision()) {
                        activity.toast("Дерево изменилось. Повторите восстановление.");
                        return;
                    }
                    applyRestoredVersion(restored, version);
                });
            } catch (Exception error) {
                activity.runOnUiThread(() -> activity.toast("Не удалось восстановить версию"));
            }
        }), "tree-version-loader").start();
    }

    private void applyRestoredVersion(TreeState restored, TreeStore.StoredVersion version) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        if (activity.store.recoveryRequired()) {
            activity.recoverLocalTree(restored);
            return;
        }
        TreeLayoutEngine.ensurePositions(restored);
        activity.replaceLocalTree(restored, false, "Восстановлена версия", versionDate(version.savedAt), saved -> {
            if (saved) {
                activity.treeView.post(() -> activity.treeView.fit());
                activity.toast("Версия восстановлена");
            }
        });
    }

    private TextView versionText(String value, int size, int color, boolean bold) {
        TextView text = new LocalizedTextView(activity);
        text.setText(value);
        text.setTextSize(size);
        text.setTextColor(color);
        text.setTypeface(bold ? activity.uiBold() : activity.ui());
        text.setIncludeFontPadding(false);
        return text;
    }

    private static String versionDate(long timestamp) {
        return new SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(new Date(timestamp));
    }

    void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (resultCode != Activity.RESULT_OK || data == null) {
            if (requestCode == MainActivity.REQ_EXPORT_FTREE && pendingVerifiedTree != null) {
                pendingVerifiedTree.delete();
                pendingVerifiedTree = null;
                pendingVerifiedTreeState = null;
            }
            releasePendingImageExport(requestCode);
            return;
        }
        if (requestCode == TreeImportPicker.REQUEST_FOLDER) { importPicker.selected(data); return; }
        if (requestCode == MainActivity.REQ_MEMORY_FILE
            || requestCode == MainActivity.REQ_MEMORY_PHOTO) {
            List<Uri> uris = new ArrayList<>();
            ClipData clipData = data.getClipData();
            if (clipData != null) {
                for (int index = 0; index < clipData.getItemCount(); index++) {
                    Uri itemUri = clipData.getItemAt(index).getUri();
                    if (itemUri != null && !uris.contains(itemUri)) uris.add(itemUri);
                }
            }
            if (data.getData() != null && !uris.contains(data.getData())) uris.add(data.getData());
            if (!uris.isEmpty()) importMemoryFilesFromUris(uris);
            return;
        }
        if (data.getData() == null) {
            releasePendingImageExport(requestCode);
            return;
        }
        Uri uri = data.getData();
        if (requestCode == REQ_RECOVERY_ORIGINAL) {
            File source = activity.store.originalForExport();
            if (source == null) { activity.toast("Исходный файл недоступен"); return; }
            new Thread(() -> {
                try (InputStream input = new java.io.FileInputStream(source); OutputStream output = exportOutput(uri)) {
                    if (output == null) throw new IOException("Файл не создан");
                    byte[] buffer = new byte[65536];
                    int count;
                    while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
                    completeExport(uri, output);
                } catch (Exception error) {
                    activity.runOnUiThread(() -> activity.toast("Не удалось сохранить исходный файл"));
                }
            }, "tree-recovery-export").start();
            return;
        }
        if (requestCode == MainActivity.REQ_IMPORT) importFromUri(uri);
        dispatchExport(requestCode, uri);
        if (requestCode == MainActivity.REQ_PHOTO) importPhotoFromUri(uri);
    }

    void saveRecoveryOriginal() {
        if (activity.store.originalForExport() == null) { activity.toast("Исходный файл недоступен"); return; }
        openExport(REQ_RECOVERY_ORIGINAL, "application/octet-stream", "family-tree-recovery-" + dateStamp() + ".ftree");
    }

    private void dispatchExport(int requestCode, Uri uri) {
        if (requestCode == MainActivity.REQ_EXPORT_FTREE) exportTreePackageToUri(uri);
        if (requestCode == MainActivity.REQ_EXPORT_JSON) exportTextToUri(uri, "json");
        if (requestCode == MainActivity.REQ_EXPORT_GEDCOM) exportTextToUri(uri, "gedcom");
        if (requestCode == MainActivity.REQ_EXPORT_HTML) exportReadableToUri(uri, true);
        if (requestCode == MainActivity.REQ_EXPORT_XML) exportReadableToUri(uri, false);
        if (requestCode == MainActivity.REQ_EXPORT_PNG) exportPngToUri(uri);
        if (requestCode == MainActivity.REQ_EXPORT_PDF) exportPdfToUri(uri);
        if (requestCode == MainActivity.REQ_EXPORT_TILES) exportTilesToUri(uri);
    }

    private OutputStream exportOutput(Uri uri) throws IOException {
        if (!TreeShareProvider.AUTHORITY.equals(uri.getAuthority())) return activity.getContentResolver().openOutputStream(uri);
        File dir = new File(activity.getCacheDir(), "shared");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Не создана папка обмена");
        String name = uri.getLastPathSegment();
        if (name == null || name.contains("/") || name.contains("\\") || name.equals("..")) throw new IOException("Недопустимое имя файла");
        return new FileOutputStream(new File(dir, name));
    }

    private void completeExport(Uri uri, OutputStream output) throws IOException {
        output.close(); // The receiving app must never see a partially written ZIP/PDF.
        activity.runOnUiThread(() -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            if (!TreeShareProvider.AUTHORITY.equals(uri.getAuthority())) { activity.toast("Файл сохранён"); return; }
            try {
                Intent send = new Intent(Intent.ACTION_SEND);
                String mime = activity.getContentResolver().getType(uri);
                if (uri.toString().endsWith(".ged")) mime = "text/x-gedcom";
                send.setType(mime == null ? "application/octet-stream" : mime);
                send.putExtra(Intent.EXTRA_STREAM, uri);
                send.setClipData(ClipData.newRawUri("Family Tree DS", uri));
                send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                activity.startActivity(Intent.createChooser(send, AppLanguage.isEnglish(activity) ? "Send tree" : "Отправить дерево"));
            } catch (Exception error) { activity.toast("Не удалось отправить: " + safeError(error)); }
        });
    }

    void handleIncomingIntent(Intent intent) {
        if (intent == null) return;
        Uri incoming = intent.getData();
        if (incoming == null && Intent.ACTION_SEND.equals(intent.getAction())) {
            Object extra = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (extra instanceof Uri) incoming = (Uri) extra;
        }
        if (incoming == null) return;
        if (Intent.ACTION_VIEW.equals(intent.getAction()) || Intent.ACTION_SEND.equals(intent.getAction())) {
            Uri uri = incoming;
            intent.setData(null);
            importFromUri(uri);
        }
    }

    private void releasePendingImageExport(int requestCode) {
        if (requestCode != MainActivity.REQ_EXPORT_PNG
            && requestCode != MainActivity.REQ_EXPORT_TILES) return;
        if (pendingImageExport != null) pendingImageExport.close();
        pendingImageExport = null;
    }

    void importFromUri(Uri uri) { importFromUri(uri, null); }

    private void importFromUri(Uri uri, android.view.DragAndDropPermissions permission) {
        if (uri == null || importing) {
            if (permission != null) permission.release();
            if (importing) activity.toast("Дождитесь окончания проверки файла");
            return;
        }
        String name = displayName(uri);
        if (!TreeImportPicker.supports(name)) {
            if (permission != null) permission.release();
            showImportFailure(uri, new IOException("Поддерживаются .ftree, .tree, .json, .ged, .gedcom, .gdz, .zip и XML Family Tree DS."));
            return;
        }
        importing = true;
        TreeState target = activity.state;
        long revision = activity.requestedSaveRevision();
        java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        importProgress = AppDialog.create(activity,R.drawable.ic_menu_import,"Проверка дерева")
            .message(name).progress("Читаем персоны, связи и фотографии…")
            .action("Отмена",false,() -> { cancelled.set(true); if (importThread != null) importThread.interrupt(); });
        importProgress.setCanceledOnTouchOutside(false);
        importProgress.setOnCancelListener(d -> { cancelled.set(true); if (importThread != null) importThread.interrupt(); });
        importProgress.show();
        Dialog progress = importProgress;
        importThread = new Thread(RuStoreReviewPrompter.operation(() -> {
            TreeStore.ImportStage staged = null;
            boolean transferred = false;
            try (InputStream raw = activity.getContentResolver().openInputStream(uri);
                 BufferedInputStream input = raw == null ? null : new BufferedInputStream(raw, 64 * 1024)) {
                if (input == null) throw new IOException("Файл не открыт");
                staged = new TreeStore.ImportStage(activity.store);
                input.mark(8); byte[] header = new byte[4]; int count = input.read(header); input.reset();
                TreeImportIO.Result result = TreePackageIO.hasZipSignature(header, count)
                    ? TreeImportIO.readZip(input, staged.store) : TreeImportIO.readText(input, staged.store);
                if (result.state == null || result.state.people.isEmpty()) throw new IOException("В файле не найдено ни одной персоны");
                TreeStore.ImportStage prepared = staged;
                transferred = true;
                activity.runOnUiThread(() -> {
                    progress.dismiss();
                    if (!cancelled.get() && !activity.isFinishing() && !activity.isDestroyed()) {
                        confirmImportedTree(result.state, name, result.notice(AppLanguage.isEnglish(activity)),
                            prepared, target, revision);
                    } else prepared.close();
                });
            } catch (Exception error) {
                activity.runOnUiThread(() -> { progress.dismiss(); if (!cancelled.get()) showImportFailure(uri, error); });
                DiagnosticsLogger.handled(activity, "import", error);
            } finally {
                if (staged != null && !transferred) staged.close();
                if (permission != null) permission.release();
                activity.runOnUiThread(() -> {
                    importing = false;
                    importThread = null;
                    if (importProgress == progress) importProgress = null;
                });
            }
        }), "tree-import");
        importThread.start();
    }

    private Dialog showImportFailure(Uri uri, Exception error) {
        if (activity.isFinishing() || activity.isDestroyed()) return null;
        String name = displayName(uri);
        String reason = safeError(error);
        boolean english = AppLanguage.isEnglish(activity);
        String message = (name.isEmpty() ? "" : name + "\n\n") + reason;
        AppDialog failure=AppDialog.create(activity,R.drawable.ic_menu_warning,english ? "Import failed" : "Импорт не выполнен")
            .message(message)
            .action(english ? "OK" : "Понятно",true,null);
        failure.show(); return failure;
    }

    private Dialog confirmImportedTree(TreeState imported, String sourceName, String notice) {
        return confirmImportedTree(imported, sourceName, notice, null, activity.state, activity.requestedSaveRevision());
    }

    private Dialog confirmImportedTree(TreeState imported, String sourceName, String notice,
                                       TreeStore.ImportStage prepared, TreeState target, long revision) {
        boolean english = AppLanguage.isEnglish(activity);
        LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(0, activity.dp(4), 0, activity.dp(4));
        TextView filename = versionText(sourceName, 14, Color.rgb(71,82,89), false);
        filename.setTextIsSelectable(true); content.addView(filename);
        TextView stats = versionText(RussianWordForms.count(english, imported.people.size(),
                "человек", "человека", "человек", "person", "people")
            + "  ·  " + RussianWordForms.count(english, imported.links.size(),
                "связь", "связи", "связей", "relationship", "relationships"), 20, Color.rgb(30,105,82), true);
        stats.setPadding(activity.dp(14),activity.dp(16),activity.dp(14),activity.dp(16));
        stats.setBackground(new MainUiKit(activity,() -> activity.uiScale).softAccentGradientBg(activity.dp(14)));
        LinearLayout.LayoutParams statsParams=new LinearLayout.LayoutParams(-1,-2);
        statsParams.setMargins(0,activity.dp(14),0,activity.dp(14)); content.addView(stats,statsParams);
        if (!notice.isEmpty()) {
            TextView warning = versionText((english ? "Check before opening\n\n" : "Обратите внимание\n\n") + notice, 14, Color.rgb(113,76,30), false);
            warning.setPadding(activity.dp(14),activity.dp(14),activity.dp(14),activity.dp(14));
            warning.setBackground(activity.panelBg(Color.rgb(255,246,226),activity.dp(12),Color.rgb(234,211,164)));
            warning.setTextIsSelectable(true);content.addView(warning);
        }
        boolean shared = activity.hasOnlineTreeBinding();
        if (shared) {
            TextView preview = versionText("Общее дерево останется открытым. Можно сохранить проверенную локальную копию импортированного дерева.",
                14, Color.rgb(71,82,89), false);
            preview.setPadding(0,activity.dp(16),0,0);
            content.addView(preview);
        } else if (shouldWarnBeforeReplacing(activity.state, imported)) {
            TextView replace = versionText(english ? "Opening replaces the current tree. To keep a separate file, cancel and use Save first."
                : "Открытие заменит текущее дерево. Если нужна отдельная копия, отмените импорт и сначала нажмите «Сохранить».",14,Color.rgb(71,82,89),false);
            replace.setPadding(0,activity.dp(16),0,0);content.addView(replace);
        }
        java.util.concurrent.atomic.AtomicBoolean claimed = new java.util.concurrent.atomic.AtomicBoolean();
        AppDialog confirmation=AppDialog.create(activity,R.drawable.ic_menu_check,english ? "Tree is ready to open" : "Дерево готово к открытию")
            .content(content).action(english ? "Cancel" : "Отмена",false,null)
            .action(shared ? "Сохранить локальную копию" : english ? "Open tree" : "Открыть дерево",true,() -> {
                claimed.set(true);
                if (shared) {
                    if (prepared != null) sharePreparedImport(imported, prepared);
                    return;
                }
                if (target != activity.state || revision != activity.requestedSaveRevision()
                    || !activity.canReplaceLocalTree()) {
                    if (prepared != null) prepared.close();
                    if (target != activity.state || revision != activity.requestedSaveRevision())
                        activity.toast("Дерево изменилось. Повторите импорт.");
                    return;
                }
                if (prepared == null) applyImportedTree(imported);
                else promoteImportedTree(imported, prepared, target, revision);
            });
        importConfirmation = confirmation;
        confirmation.setOnDismissListener(ignored -> {
            if (importConfirmation == confirmation) importConfirmation = null;
            if (prepared != null && !claimed.get()) prepared.close();
        });
        confirmation.show(); return confirmation;
    }

    private void sharePreparedImport(TreeState imported, TreeStore.ImportStage prepared) {
        new Thread(() -> {
            File archive = null;
            try {
                archive = TreePackageIO.createVerified(imported, prepared.store, "copy");
                String filename = "family-tree-local-" + java.util.UUID.randomUUID() + ".ftree";
                File directory = new File(activity.getCacheDir(), "shared");
                if (!directory.exists() && !directory.mkdirs()) throw new IOException("Не создана папка обмена");
                File result = new File(directory, filename);
                try (InputStream input = new java.io.FileInputStream(archive); FileOutputStream output = new FileOutputStream(result)) {
                    byte[] buffer = new byte[65536];
                    int count;
                    while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
                }
                activity.runOnUiThread(() -> {
                    if (!activity.isDestroyed() && !activity.isFinishing()) {
                        Uri uri = TreeShareProvider.uriFor(filename);
                        Intent send = new Intent(Intent.ACTION_SEND).setType(TreePackageIO.MIME_TYPE)
                            .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        send.setClipData(ClipData.newRawUri(filename, uri));
                        activity.startActivity(Intent.createChooser(send, activity.tr("Поделиться деревом")));
                    }
                });
            } catch (Exception error) {
                activity.runOnUiThread(() -> activity.toast("Экспорт не выполнен: " + safeError(error)));
            } finally {
                if (archive != null) archive.delete();
                prepared.close();
            }
        }, "tree-import-copy").start();
    }

    private void promoteImportedTree(TreeState imported, TreeStore.ImportStage prepared, TreeState target, long revision) {
        importing = true;
        new Thread(() -> {
            try {
                prepared.promote(activity.store, imported);
                activity.runOnUiThread(() -> {
                    importing = false;
                    if (target == activity.state && revision == activity.requestedSaveRevision()) applyImportedTree(imported);
                    else activity.toast("Дерево изменилось. Повторите импорт.");
                });
            } catch (Exception error) {
                activity.runOnUiThread(() -> { importing = false; activity.toast("Импорт не выполнен: " + safeError(error)); });
            } finally { prepared.close(); }
        }, "tree-import-media").start();
    }

    static boolean shouldWarnBeforeReplacing(TreeState current, TreeState imported) {
        return current != null
            && imported != null
            && !current.people.isEmpty()
            && current != imported;
    }

    private void applyImportedTree(TreeState imported) {
        if (activity.isFinishing() || activity.isDestroyed() || imported == null) return;
        if (!activity.canReplaceLocalTree()) return;
        // Imported people are real records, even if a source file carried local starter metadata.
        for (Person person : imported.people.values()) person.starterPlaceholder = false;
        activity.applyAutoArrangePreference(imported);
        TreeLayoutEngine.ensurePositions(imported);
        activity.replaceLocalTree(imported, true, "Импортировано дерево", "", saved -> {
            if (!saved) return;
            activity.treeView.post(() -> activity.treeView.fit());
            DiagnosticsLogger.breadcrumb(activity, "import.finish");
            AnalyticsReporter.treeImported(activity.state);
            activity.toast("Дерево импортировано");
            activity.onTreeImportedForReview();
        });
    }

    void openPhotoPicker() {
        Intent intent;
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            intent = new Intent(android.provider.MediaStore.ACTION_PICK_IMAGES);
            intent.setType("image/*");
        } else {
            intent = new Intent(
                Intent.ACTION_PICK,
                android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI);
            intent.setDataAndType(
                android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                "image/*");
        }
        activity.startActivityForResult(intent, MainActivity.REQ_PHOTO);
    }

    void savePreviewPhotoToGallery() {
        String mediaId = activity.pendingPreviewPhotoMediaId;
        String dataUrl = activity.pendingPreviewPhotoDataUrl;
        activity.pendingPreviewPhotoMediaId = "";
        activity.pendingPreviewPhotoDataUrl = "";
        if (mediaId.isEmpty() && dataUrl.isEmpty()) return;
        String extension = photoExtension(mediaId, dataUrl);
        String mime = "png".equals(extension)
            ? "image/png"
            : "webp".equals(extension) ? "image/webp" : "image/jpeg";
        String filename = "FamilyTreeDS_photo_" + dateStamp() + "." + extension;
        new Thread(RuStoreReviewPrompter.operation(() -> {
            Uri destination = null;
            try {
                ContentValues values = new ContentValues();
                values.put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, filename);
                values.put(android.provider.MediaStore.Images.Media.MIME_TYPE, mime);
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    values.put(
                        android.provider.MediaStore.Images.Media.RELATIVE_PATH,
                        android.os.Environment.DIRECTORY_PICTURES + "/Family Tree DS");
                    values.put(android.provider.MediaStore.Images.Media.IS_PENDING, 1);
                } else {
                    File directory = new File(
                        android.os.Environment.getExternalStoragePublicDirectory(
                            android.os.Environment.DIRECTORY_PICTURES),
                        "Family Tree DS");
                    if (!directory.isDirectory() && !directory.mkdirs()) {
                        throw new IOException("Не удалось создать папку Family Tree DS");
                    }
                    values.put(
                        android.provider.MediaStore.Images.Media.DATA,
                        new File(directory, filename).getAbsolutePath());
                }
                destination = activity.getContentResolver().insert(
                    android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    values);
                if (destination == null) throw new IOException("Галерея недоступна");
                try (OutputStream output = activity.getContentResolver().openOutputStream(destination)) {
                    if (output == null) throw new IOException("Не удалось открыть фото");
                    if (!mediaId.isEmpty()) {
                        activity.store.mediaStore().copyTo(mediaId, output);
                    } else {
                        int comma = dataUrl.indexOf(',');
                        if (comma < 0 || comma + 1 >= dataUrl.length()) throw new IOException("Фото повреждено");
                        byte[] bytes = Base64.decode(dataUrl.substring(comma + 1), Base64.DEFAULT);
                        output.write(bytes);
                    }
                    output.flush();
                }
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    ContentValues ready = new ContentValues();
                    ready.put(android.provider.MediaStore.Images.Media.IS_PENDING, 0);
                    activity.getContentResolver().update(destination, ready, null, null);
                }
                activity.runOnUiThread(() -> activity.toast("Фото сохранено в галерею без потери качества"));
            } catch (Exception error) {
                if (destination != null) {
                    try {
                        activity.getContentResolver().delete(destination, null, null);
                    } catch (RuntimeException ignored) {}
                }
                DiagnosticsLogger.handled(activity, "photo.gallery", error);
                activity.runOnUiThread(() -> activity.toast("Фото не сохранено: " + error.getMessage()));
            }
        }), "photo-gallery-export").start();
    }

    private static String photoExtension(String mediaId, String dataUrl) {
        String source = mediaId == null ? "" : mediaId.trim().toLowerCase(Locale.ROOT);
        int dot = source.lastIndexOf('.');
        if (dot >= 0 && dot + 1 < source.length()) {
            String candidate = source.substring(dot + 1);
            if ("png".equals(candidate) || "webp".equals(candidate)
                || "jpg".equals(candidate) || "jpeg".equals(candidate)) {
                return "jpeg".equals(candidate) ? "jpg" : candidate;
            }
        }
        String legacy = dataUrl == null ? "" : dataUrl.trim().toLowerCase(Locale.ROOT);
        if (legacy.startsWith("data:image/png")) return "png";
        if (legacy.startsWith("data:image/webp")) return "webp";
        return "jpg";
    }

    void openMemoryFilePicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        activity.startActivityForResult(intent, MainActivity.REQ_MEMORY_FILE);
    }

    void openMemoryPhotoPicker() {
        Intent intent;
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            intent = new Intent(android.provider.MediaStore.ACTION_PICK_IMAGES);
            intent.setType("image/*");
        } else {
            intent = new Intent(
                Intent.ACTION_PICK,
                android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI);
            intent.setDataAndType(
                android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                "image/*");
        }
        activity.startActivityForResult(intent, MainActivity.REQ_MEMORY_PHOTO);
    }

    void importPhotoFromUri(Uri uri) {
        TreeState target = activity.state;
        Person person = target.people.get(activity.pendingPhotoPersonId);
        activity.pendingPhotoPersonId = "";
        if (person == null || !activity.requireEditingEnabled() || closed) return;
        activity.toast("Загрузка фото…");
        mediaImporter.execute(RuStoreReviewPrompter.operation(() -> {
            try (InputStream input = activity.getContentResolver().openInputStream(uri)) {
                if (input == null) throw new IOException("Фото не открыто");
                String mime = activity.getContentResolver().getType(uri);
                TreeMediaStore.StoredMedia stored = activity.store.mediaStore().importPhoto(input, displayName(uri),
                    mime == null || mime.trim().isEmpty() ? "image/jpeg" : mime);
                activity.runOnUiThread(() -> {
                    if (closed || activity.isDestroyed() || activity.state != target
                            || target.people.get(person.id) != person || !activity.requireEditingEnabled()) return;
                    activity.recordUndo("Добавлено фото", person.name.isEmpty() ? "Без имени" : person.name);
                    person.photoMediaId = stored.id; person.photo = "";
                    person.avatarScale = 1f; person.avatarOffsetX = person.avatarOffsetY = 0f;
                    activity.saveToast("Фото загружено"); activity.bindState(); activity.refreshOpenPersonEditor();
                });
            } catch (Exception error) {
                activity.runOnUiThread(() -> { if (!closed) activity.toast("Фото не загружено: " + safeError(error)); });
            }
        }));
    }

    void importMemoryFileFromUri(Uri uri) {
        if (uri == null) return;
        importMemoryFilesFromUris(Collections.singletonList(uri));
    }

    private void importMemoryFilesFromUris(List<Uri> uris) {
        Person person = activity.state.people.get(activity.pendingMemoryPersonId);
        activity.pendingMemoryPersonId = "";
        activity.pendingMemoryTitle = "";
        activity.pendingMemoryText = "";
        if (person == null
            || uris == null
            || uris.isEmpty()) return;
        if (!activity.requireEditingEnabled()) return;
        TreeState target = activity.state;
        if (closed) return;
        List<Uri> selected = new ArrayList<>(uris);
        activity.toast("Загрузка файлов…");
        mediaImporter.execute(RuStoreReviewPrompter.operation(() -> {
        List<MemoryAttachment> attachments = new ArrayList<>();
        int failed = 0;
        for (Uri uri : selected) {
            if (uri == null || Thread.currentThread().isInterrupted()) continue;
            try (InputStream input = activity.getContentResolver().openInputStream(uri)) {
                if (input == null) throw new IllegalStateException("Файл не открыт");
                String mime = activity.getContentResolver().getType(uri);
                if (mime == null || mime.trim().isEmpty()) mime = "application/octet-stream";
                String filename = displayName(uri);
                TreeMediaStore.StoredMedia stored = activity.store.mediaStore().importAttachment(
                    input,
                    filename,
                    mime);
                MemoryAttachment attachment = new MemoryAttachment();
                attachment.id = "a_" + java.util.UUID.randomUUID().toString().replace("-", "");
                attachment.filename = filename;
                attachment.mimeType = stored.mimeType;
                attachment.type = memoryTypeFromMime(mime);
                attachment.mediaId = stored.id;
                attachment.size = stored.size;
                attachment.data = "";
                attachments.add(attachment);
            } catch (Exception ignored) {
                failed++;
            }
        }
        int failures = failed;
        activity.runOnUiThread(() -> {
            if (closed || activity.isDestroyed() || activity.state != target || target.people.get(person.id) != person) return;
            if (attachments.isEmpty()) activity.toast("Файлы не добавлены");
            else if (activity.requireEditingEnabled()) activity.addMemoryDraftAttachments(person.id, attachments, failures);
        });
        }));
    }

    private String displayName(Uri uri) {
        try (Cursor cursor = activity.getContentResolver().query(
            uri,
            new String[]{OpenableColumns.DISPLAY_NAME},
            null,
            null,
            null)) {
            if (cursor != null && cursor.moveToFirst()) {
                String name = cursor.getString(0);
                if (name != null && !name.trim().isEmpty()) {
                    name = name.trim();
                    return name.length() > 180 ? name.substring(0, 180) : name;
                }
            }
        } catch (Exception ignored) {
        }
        return safeUriName(uri);
    }

    void exportTextToUri(Uri uri, String kind) {
        if (uri == null) return;
        TreeState exportState = TreeStateCopier.copy(activity.state);
        activity.toast("Подготовка файла…");
        new Thread(RuStoreReviewPrompter.operation(() -> {
            try (OutputStream output = exportOutput(uri)) {
                if (output == null) throw new IllegalStateException("Файл не создан");
                String text = "gedcom".equals(kind)
                    ? exportGedcomText(exportState)
                    : activity.store.exportText(exportState);
                output.write(text.getBytes(StandardCharsets.UTF_8));
                AnalyticsReporter.treeExported("gedcom".equals(kind) ? "gedcom" : "json", exportState);
                completeExport(uri, output);
            } catch (Exception error) {
                DiagnosticsLogger.handled(activity, "export.text", error);
                activity.runOnUiThread(() ->
                    activity.toast("Экспорт не выполнен: " + safeError(error)));
            }
        }), "tree-text-export").start();
    }

    private void exportReadableToUri(Uri uri, boolean html) {
        if (uri == null) return;
        TreeState snapshot = TreeStateCopier.copy(activity.state);
        boolean english = AppLanguage.isEnglish(activity);
        RewardWallet wallet = html ? new RewardWallet(activity) : null;
        TreeReadableExport.HtmlStyles styles = wallet == null ? null : new TreeReadableExport.HtmlStyles(
            wallet.selected(RewardCatalog.CANVAS_BACKGROUNDS), wallet.selected(RewardCatalog.CARD_THEMES),
            wallet.selected(RewardCatalog.CARD_EDGES), wallet.selected(RewardCatalog.LINK_STYLES));
        TreeHtmlArtwork artwork = html ? new TreeHtmlArtwork(activity, snapshot, activity.store.mediaStore(), styles) : null;
        activity.toast("Подготовка файла…");
        new Thread(RuStoreReviewPrompter.operation(() -> {
            try (TreeHtmlArtwork ignored = artwork; OutputStream output = exportOutput(uri)) {
                if (output == null) throw new IOException("Файл не создан");
                java.io.Writer writer = new java.io.OutputStreamWriter(output, StandardCharsets.UTF_8);
                TreeReadableExport.Photos photos = person -> {
                    if (person.photoMediaId == null || person.photoMediaId.isEmpty()) return person.photo;
                    if (!activity.store.mediaStore().exists(person.photoMediaId)) throw new IOException("Не найдено фото: " + person.name);
                    Bitmap bitmap = activity.store.mediaStore().decodeBitmap(person.photoMediaId, 320);
                    if (bitmap == null) throw new IOException("Не удалось прочитать фото: " + person.name);
                    try {
                        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                        if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 82, bytes)) throw new IOException("Не удалось подготовить фото");
                        return "data:image/jpeg;base64," + android.util.Base64.encodeToString(bytes.toByteArray(), android.util.Base64.NO_WRAP);
                    } finally { bitmap.recycle(); }
                };
                if (html) {
                    String template;
                    try (InputStream input = activity.getAssets().open("tree-export.html")) { template = readUtf8Limited(input, 1024 * 1024); }
                    TreeReadableExport.html(snapshot, writer, template, english, styles, photos, artwork);
                } else TreeReadableExport.xml(snapshot, writer, photos);
                writer.flush();
                AnalyticsReporter.treeExported(html ? "html" : "xml", snapshot);
                completeExport(uri, output);
            } catch (Exception error) {
                DiagnosticsLogger.handled(activity, "export.readable", error);
                activity.runOnUiThread(() -> activity.toast("Экспорт не выполнен: " + safeError(error)));
            }
        }), "tree-readable-export").start();
    }

    void exportTreePackageToUri(Uri uri) {
        if (uri == null) return;
        DiagnosticsLogger.breadcrumb(activity, "export.ftree.start");
        activity.toast("Создание .ftree…");
        File prepared = pendingVerifiedTree;
        TreeState exportState = pendingVerifiedTreeState;
        pendingVerifiedTree = null;
        pendingVerifiedTreeState = null;
        if (prepared == null || exportState == null) {
            activity.toast("Подготовленный файл недоступен. Повторите экспорт.");
            return;
        }
        new Thread(RuStoreReviewPrompter.operation(() -> {
            try {
                try (OutputStream output = exportOutput(uri); InputStream input = new java.io.FileInputStream(prepared)) {
                    if (output == null) throw new IllegalStateException("Файл не создан");
                    byte[] buffer = new byte[65536];
                    int count;
                    while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
                    output.close();
                    boolean verified = false;
                    try (InputStream delivered = activity.getContentResolver().openInputStream(uri)) {
                        if (delivered != null) {
                            if (!TreePackageIO.sameContent(prepared, delivered))
                                throw new IllegalStateException("Сохранённый файл не совпадает с проверенной копией");
                            verified = true;
                        }
                    } catch (IOException | SecurityException cannotRead) {
                        // Some SAF providers grant write access only.
                    }
                    AnalyticsReporter.treeExported("ftree", exportState);
                    if (TreeShareProvider.AUTHORITY.equals(uri.getAuthority())) completeExport(uri, output);
                    else {
                        String status = verified ? "Файл сохранён и проверен" : "Файл сохранён. Копия проверена до записи.";
                        activity.runOnUiThread(() -> activity.toast(status));
                    }
                    DiagnosticsLogger.breadcrumb(activity, "export.ftree.finish");
                }
            } catch (Exception error) {
                DiagnosticsLogger.handled(activity, "export.ftree", error);
                activity.runOnUiThread(() ->
                    activity.toast("Экспорт не выполнен: " + safeError(error)));
            } finally { prepared.delete(); }
        }), "tree-package-export").start();
    }

    void exportPngToUri(Uri uri) { exportImageToUri(uri, false); }

    void exportTilesToUri(Uri uri) { exportImageToUri(uri, true); }

    private void exportImageToUri(Uri uri, boolean split) {
        if (uri == null) return;
        TreeImageExport export = pendingImageExport;
        pendingImageExport = null;
        if (export == null) {
            activity.toast("Откройте предпросмотр PNG и выберите параметры ещё раз");
            return;
        }
        ExportLayout layout = export.layout(PNG_QUALITY_SCALES[pendingPngQuality],
            PNG_QUALITY_MAX_PIXELS[pendingPngQuality]);
        activity.toast(split ? "Создание частей PNG…" : "Создание PNG…");
        new Thread(RuStoreReviewPrompter.operation(() -> {
            try (OutputStream output = exportOutput(uri)) {
                if (output == null) throw new IOException("Файл не создан");
                if (split) writeImageArchive(export, layout, output);
                else {
                    Bitmap bitmap = export.tile(layout, 0, 0);
                    try { compressPng(bitmap, output); }
                    finally { bitmap.recycle(); }
                }
                AnalyticsReporter.treeExported(split ? "png_tiles_zip" : "png", export.state);
                completeExport(uri, output);
            } catch (Exception | OutOfMemoryError error) {
                DiagnosticsLogger.handled(activity, "export.image", error);
                activity.runOnUiThread(() -> activity.toast("PNG не создан: " + safeError(error)));
            } finally {
                activity.runOnUiThread(export::close);
            }
        }), "tree-image-export").start();
    }

    private static void compressPng(Bitmap bitmap, OutputStream output) throws IOException {
        if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            throw new IOException("Не удалось закодировать PNG");
    }

    private void writeImageArchive(TreeImageExport export, ExportLayout layout, OutputStream output) throws Exception {
        try (ZipOutputStream zip = new ZipOutputStream(output)) {
            zip.setLevel(0);
            org.json.JSONArray tiles = new org.json.JSONArray();
            for (int row = 0; row < layout.rows; row++) {
                for (int column = 0; column < layout.columns; column++) {
                    final int r = row, c = column;
                    Bitmap bitmap = export.tile(layout, c, r);
                    String name = String.format(Locale.US, "tiles/tile-r%02d-c%02d.png", row + 1, column + 1);
                    try {
                        zip.putNextEntry(new ZipEntry(name));
                        compressPng(bitmap, zip);
                        zip.closeEntry();
                        tiles.put(new JSONObject().put("file", name).put("x", layout.x(column))
                            .put("y", layout.y(row)).put("width", bitmap.getWidth()).put("height", bitmap.getHeight()));
                    } finally { bitmap.recycle(); }
                }
            }
            ExportLayout overviewLayout = new ExportLayout(export.crop.width(), export.crop.height(),
                Math.min(1400f / export.crop.width(), 1400f / export.crop.height()), 2_000_000L, 0, 0);
            Bitmap overview = export.tile(overviewLayout, 0, 0);
            try {
                android.graphics.Canvas canvas = new android.graphics.Canvas(overview);
                Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
                line.setColor(Color.rgb(0, 126, 116)); line.setStrokeWidth(2f);
                for (int col = 1; col < layout.columns; col++) {
                    float x = overview.getWidth() * layout.x(col) / (float) layout.width;
                    canvas.drawLine(x, 0, x, overview.getHeight(), line);
                }
                for (int row = 1; row < layout.rows; row++) {
                    float y = overview.getHeight() * layout.y(row) / (float) layout.height;
                    canvas.drawLine(0, y, overview.getWidth(), y, line);
                }
                zip.putNextEntry(new ZipEntry("overview.png"));
                compressPng(overview, zip); zip.closeEntry();
            } finally { overview.recycle(); }
            JSONObject manifest = new JSONObject().put("format", "ru.drshapaya.familytree.tiles")
                .put("version", 2).put("width", layout.width).put("height", layout.height)
                .put("columns", layout.columns).put("rows", layout.rows)
                .put("verticalCuts", export.verticalCuts).put("horizontalCuts", export.horizontalCuts)
                .put("left", export.crop.left).put("top", export.crop.top)
                .put("right", export.crop.right).put("bottom", export.crop.bottom)
                .put("tiles", tiles);
            zip.putNextEntry(new ZipEntry("manifest.json"));
            zip.write(manifest.toString(2).getBytes(StandardCharsets.UTF_8)); zip.closeEntry();
        }
    }

    void exportPdfToUri(Uri uri) {
        if (uri == null) return;
        TreeState exportState = TreeStateCopier.copy(activity.state);
        String pageSize = pendingPdfPage;
        boolean landscape = pendingPdfLandscape;
        int requestedScale = pendingPdfScale;
        boolean monochrome = pendingPdfMonochrome;
        boolean fitPage = pendingPdfFit;
        String frame = RewardCatalog.belongsToCategory(pendingPdfFrame, RewardCatalog.EXPORT_FRAMES)
            ? pendingPdfFrame
            : new RewardWallet(activity).selected(RewardCatalog.EXPORT_FRAMES);
        activity.toast("Создание PDF…");
        DiagnosticsLogger.breadcrumb(activity, "export.pdf.start");
        new Thread(RuStoreReviewPrompter.operation(() -> {
            try (OutputStream output = exportOutput(uri)) {
                if (output == null) throw new IOException("Файл не создан");
                writePdf(
                    exportState,
                    output,
                    pageSize,
                    landscape,
                    requestedScale,
                    monochrome, fitPage, frame);
                AnalyticsReporter.treeExported("pdf", exportState);
                DiagnosticsLogger.breadcrumb(activity, "export.pdf.finish");
                completeExport(uri, output);
            } catch (Exception error) {
                DiagnosticsLogger.handled(activity, "export.pdf", error);
                activity.runOnUiThread(() ->
                    activity.toast("PDF не создан: " + safeError(error)));
            } catch (OutOfMemoryError error) {
                DiagnosticsLogger.handled(activity, "export.pdf.oom", error);
                activity.runOnUiThread(() ->
                    activity.toast("PDF не создан: недостаточно памяти"));
            }
        }), "tree-pdf-export").start();
    }

    private void writePdf(
        TreeState exportState,
        OutputStream output,
        String pageSize,
        boolean landscape,
        int requestedScale,
        boolean monochrome, boolean fitPage, String frame
    ) throws Exception {
        int portraitWidth = "A3".equals(pageSize) ? 842 : 595;
        int portraitHeight = "A3".equals(pageSize) ? 1191 : 842;
        int pageWidth = landscape ? portraitHeight : portraitWidth;
        int pageHeight = landscape ? portraitWidth : portraitHeight;
        float margin = 28f;
        float footer = 18f;
        float renderScale = 0.55f * Math.max(25, Math.min(100, requestedScale)) / 100f;
        float contentWidth = pageWidth - margin * 2f;
        float contentHeight = pageHeight - margin * 2f - footer;

        TreeDocumentRenderer renderer = new TreeDocumentRenderer(
            activity,
            exportState,
            activity.store.mediaStore());
        RectF bounds = renderer.bounds();
        if (fitPage) renderScale = ExportLayout.fitPdfScale(bounds.width(), bounds.height(), contentWidth, contentHeight);
        float pageWorldWidth = contentWidth / renderScale;
        float pageWorldHeight = contentHeight / renderScale;
        int columns = fitPage ? 1 : Math.max(1, (int) Math.ceil(bounds.width() / pageWorldWidth));
        int rows = fitPage ? 1 : Math.max(1, (int) Math.ceil(bounds.height() / pageWorldHeight));
        long pageCount = (long) columns * rows;
        if (pageCount > 120L) {
            renderer.clear();
            throw new IOException(
                "Получается " + pageCount + " страниц. Уменьшите масштаб PDF");
        }

        PdfDocument document = new PdfDocument();
        Paint footerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        footerPaint.setColor(Color.DKGRAY);
        footerPaint.setTextSize(9f);
        try {
            int number = 1;
            for (int row = 0; row < rows; row++) {
                for (int column = 0; column < columns; column++) {
                    PdfDocument.PageInfo info = new PdfDocument.PageInfo.Builder(
                        pageWidth,
                        pageHeight,
                        number).create();
                    PdfDocument.Page page = document.startPage(info);
                    page.getCanvas().drawColor(Color.WHITE);
                    RectF world = new RectF(
                        bounds.left + column * pageWorldWidth,
                        bounds.top + row * pageWorldHeight,
                        bounds.left + (column + 1) * pageWorldWidth,
                        bounds.top + (row + 1) * pageWorldHeight);
                    RectF target = new RectF(
                        margin,
                        margin,
                        pageWidth - margin,
                        pageHeight - margin - footer);
                    if (fitPage) {
                        world.set(bounds);
                        float w = bounds.width() * renderScale, h = bounds.height() * renderScale;
                        target.set(margin + (contentWidth - w) / 2f, margin + (contentHeight - h) / 2f,
                            margin + (contentWidth + w) / 2f, margin + (contentHeight + h) / 2f);
                    }
                    renderer.render(page.getCanvas(), world, target, renderScale, monochrome);
                    ExportDecoration.draw(page.getCanvas(), new RectF(8, 8, pageWidth - 8,
                        pageHeight - margin), frame, monochrome);
                    String caption = "Family Tree DS " + MainActivity.VERSION_NAME
                        + " · " + number + "/" + pageCount
                        + (AppLanguage.isEnglish(activity)
                            ? " · row " + (row + 1) + ", column " + (column + 1)
                            : " · ряд " + (row + 1) + ", колонка " + (column + 1));
                    page.getCanvas().drawText(
                        caption,
                        margin,
                        pageHeight - margin + 2f,
                        footerPaint);
                    document.finishPage(page);
                    number++;
                }
            }
            document.writeTo(output);
        } finally {
            document.close();
            renderer.clear();
        }
    }

    String exportGedcomText() {
        return exportGedcomText(activity.state);
    }

    private String exportGedcomText(TreeState sourceState) {
        return GedcomWriter.write(sourceState);
    }

    void shareJsonText() {
        try {
            String filename = "family-tree-" + dateStamp() + ".json";
            File directory = new File(activity.getCacheDir(), "shared");
            if (!directory.exists() && !directory.mkdirs()) throw new IllegalStateException("Не создана папка обмена");
            File file = new File(directory, filename);
            try (FileOutputStream output = new FileOutputStream(file)) {
                output.write(activity.store.exportText(activity.state).getBytes(StandardCharsets.UTF_8));
            }
            AnalyticsReporter.treeExported("json_share", activity.state);
            Uri uri = TreeShareProvider.uriFor(filename);
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("application/json");
            send.putExtra(Intent.EXTRA_SUBJECT, activity.tr("Семейное древо (JSON)"));
            send.putExtra(Intent.EXTRA_TITLE, filename);
            send.putExtra(Intent.EXTRA_STREAM, uri);
            send.setClipData(ClipData.newRawUri(filename, uri));
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            activity.startActivity(Intent.createChooser(
                send,
                activity.tr("Поделиться деревом (JSON)")));
        } catch (Exception error) {
            activity.toast("Не удалось поделиться: " + error.getMessage());
        }
    }

    void shareTreePackage() {
        prepareTreeExport(TreeStateCopier.copy(activity.state), "family-tree-" + dateStamp() + ".ftree", true);
    }

    void shareCompatibleTreePackage() {
        prepareTreeExport(TreeStateCopier.copy(activity.state), "family-tree-" + dateStamp() + ".ftree", true, true);
    }

    void saveOnlineBackupCopy(TreeState snapshot) {
        prepareTreeExport(TreeStateCopier.copy(snapshot), "family-tree-backup-" + dateStamp() + ".ftree", false);
    }

    private static String readUtf8Limited(InputStream input, long maxBytes) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[64 * 1024];
        long total = 0L;
        int read;
        while ((read = input.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new IOException("Файл дерева превышает "
                    + TreeMediaStore.humanSize(maxBytes));
            }
            output.write(buffer, 0, read);
        }
        return output.toString(StandardCharsets.UTF_8.name());
    }

    private static String safeError(Throwable error) {
        if (error instanceof java.util.concurrent.ExecutionException && error.getCause() != null)
            return safeError(error.getCause());
        if (error instanceof OutOfMemoryError) return "недостаточно памяти; уменьшите качество или добавьте разрезы";
        String message = error == null ? "" : error.getMessage();
        return message == null || message.trim().isEmpty()
            ? "неизвестная ошибка"
            : message.trim();
    }

    static String cleanGed(String value) {
        return value == null ? "" : value.replace('\n', ' ').replace('\r', ' ').trim();
    }

    static String gedDate(String day, String month, String year) {
        if (year == null || year.trim().isEmpty()) return "";
        String[] months = {"", "JAN", "FEB", "MAR", "APR", "MAY", "JUN", "JUL", "AUG", "SEP", "OCT", "NOV", "DEC"};
        int monthIndex = 0;
        try {
            monthIndex = month == null || month.isEmpty() ? 0 : Integer.parseInt(month);
        } catch (Exception ignored) {
            monthIndex = 0;
        }
        if (day != null && !day.isEmpty() && monthIndex >= 1 && monthIndex <= 12) return day + " " + months[monthIndex] + " " + year;
        if (monthIndex >= 1 && monthIndex <= 12) return months[monthIndex] + " " + year;
        return year;
    }

    static String safeUriName(Uri uri) {
        String name = uri == null ? "" : uri.getLastPathSegment();
        if (name == null || name.trim().isEmpty()) return "Файл";
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0 && slash + 1 < name.length()) name = name.substring(slash + 1);
        return name.length() > 180 ? name.substring(0, 180) : name;
    }

    static String memoryTypeFromMime(String mime) {
        if (mime == null) return "document";
        if (mime.startsWith("image/")) return "photo";
        if (mime.startsWith("audio/")) return "audio";
        if (mime.startsWith("video/")) return "video";
        if (mime.startsWith("text/")) return "source";
        return "document";
    }

    static String dateStamp() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
    }

}
