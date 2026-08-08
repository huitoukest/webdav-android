package com.tingfeng.webdav.client.controller;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.ListAdapter;
import androidx.recyclerview.widget.RecyclerView;

import com.tingfeng.util.java.base.common.utils.ObjectUtils;
import com.tingfeng.util.java.base.common.utils.datetime.DateUtils;
import com.tingfeng.webdav.R;
import com.tingfeng.webdav.client.bean.RemoteFileInfo;
import com.tingfeng.webdav.client.bean.WebdavConfig;
import com.tingfeng.webdav.client.constant.CloudProvider;
import com.tingfeng.webdav.client.uil.AppUtil;
import com.tingfeng.webdav.client.uil.ConfigUtil;
import com.tingfeng.webdav.client.uil.DLNAUtil;
import com.tingfeng.webdav.client.uil.PermissionUtil;

import com.thegrizzlylabs.sardineandroid.impl.SardineException;

import org.fourthline.cling.android.FixedAndroidLogHandler;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

public class MainActivity extends Activity implements ContentController.ContentCallback {

    private static final int HTTP_UNAUTHORIZED = 401;
    private static final int HTTP_FORBIDDEN = 403;
    private static final long DEVICE_TIMEOUT_MILLS = 10000L;
    private static final long SEARCH_DEBOUNCE_MILLS = 1000L;
    private static final long CAST_RESULT_RESTORE_MILLS = 2000L;

    private LinearLayout loginFormLayout;
    private Spinner providerSpinner;
    private EditText accountInput;
    private EditText passwordInput;
    private EditText baseUrlInput;
    private Button loginBtn;

    private boolean contentMode = false;
    private EditText searchInput;
    private ImageView searchClearBtn;
    private RecyclerView fileRecyclerView;
    private View loadingMask;
    private FileListAdapter fileListAdapter;
    private final List<RemoteFileInfo> fullListCache = new ArrayList<>();
    private final Handler searchHandler = new Handler(Looper.getMainLooper());
    private ContentController contentController;

    private Dialog playDialog;
    private TextView dialogFileName;
    private View localNetSection;
    private TextView localNetUrl;
    private Button copyUrlBtn;
    private RecyclerView deviceRecyclerView;
    private TextView deviceEmptyText;
    private DeviceAdapter deviceAdapter;
    private final Handler deviceTimeoutHandler = new Handler(Looper.getMainLooper());
    private boolean deviceTimeoutShown = false;
    private String currentPlayRemoteUrl;
    private String currentPlayFileName;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        loginFormLayout = findViewById(R.id.loginFormLayout);
        providerSpinner = findViewById(R.id.providerSpinner);
        accountInput = findViewById(R.id.accountInput);
        passwordInput = findViewById(R.id.passwordInput);
        baseUrlInput = findViewById(R.id.baseUrlInput);
        loginBtn = findViewById(R.id.loginBtn);

        initProviderSpinner();
        restoreConfig();
        loginBtn.setOnClickListener(v -> onLoginClick());

        if (!PermissionUtil.hasPermissions(getApplicationContext())) {
            PermissionUtil.requestPermissions(this);
        }
        org.seamless.util.logging.LoggingUtil.resetRootHandler(
                new FixedAndroidLogHandler()
        );
    }

    private void initProviderSpinner(){
        CloudProvider[] providers = CloudProvider.values();
        ArrayAdapter<CloudProvider> adapter = new ArrayAdapter<CloudProvider>(this, android.R.layout.simple_spinner_item, providers) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                TextView tv = (TextView) super.getView(position, convertView, parent);
                tv.setText(getItem(position).getDisplayName());
                return tv;
            }

            @Override
            public View getDropDownView(int position, View convertView, ViewGroup parent) {
                TextView tv = (TextView) super.getDropDownView(position, convertView, parent);
                tv.setText(getItem(position).getDisplayName());
                return tv;
            }
        };
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        providerSpinner.setAdapter(adapter);
        providerSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                onProviderChange((CloudProvider) parent.getItemAtPosition(position));
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
    }

    private void onProviderChange(CloudProvider provider){
        if(provider.getDefaultUrl() != null && !provider.getDefaultUrl().isEmpty()){
            baseUrlInput.setText(provider.getDefaultUrl());
        }
        baseUrlInput.setEnabled(provider == CloudProvider.CUSTOM);
        // 禁用态保持黑色文字（对齐 HTML readOnly 样式，避免系统禁用态变灰）
        baseUrlInput.setTextColor(Color.BLACK);
    }

    private void restoreConfig(){
        try {
            File data = this.getFilesDir();
            WebdavConfig saved = ConfigUtil.readConfig(data.getAbsolutePath());
            if(saved == null){
                return;
            }
            accountInput.setText(saved.getUserName());
            passwordInput.setText(saved.getPassword());
            baseUrlInput.setText(saved.getBaseUrl());
            CloudProvider provider = CloudProvider.fromName(saved.getProviderName());
            for (int i = 0; i < providerSpinner.getCount(); i++) {
                if(providerSpinner.getItemAtPosition(i) == provider){
                    providerSpinner.setSelection(i);
                    break;
                }
            }
        }catch (IOException e){
            e.printStackTrace();
        }
    }

    private void onLoginClick(){
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if(imm != null){
            imm.hideSoftInputFromWindow(loginBtn.getWindowToken(), 0);
        }
        String account = accountInput.getText().toString().trim();
        String password = passwordInput.getText().toString().trim();
        String baseUrl = baseUrlInput.getText().toString().trim();
        if(ObjectUtils.isAnyEmpty(account, password, baseUrl)){
            Toast.makeText(this, "账号、密码、基础url不能为空", Toast.LENGTH_LONG).show();
            return;
        }
        WebdavConfig webdavConfig = new WebdavConfig();
        webdavConfig.setUserName(account);
        webdavConfig.setPassword(password);
        webdavConfig.setBaseUrl(baseUrl);
        webdavConfig.setProviderName(((CloudProvider) providerSpinner.getSelectedItem()).name());

        setLoginLoading(true);
        AppUtil.executeInListPool(() -> {
            boolean success = false;
            String errorMsg = null;
            try {
                File data = this.getFilesDir();
                ConfigUtil.saveConfig(webdavConfig, data.getAbsolutePath());
                ContentController contentController = ContentController.getInstance(this, this);
                contentController.setWebConfig(webdavConfig);
                contentController.verifyLogin();
                success = true;
            } catch (SardineException e) {
                int status = e.getStatusCode();
                if(status == HTTP_UNAUTHORIZED || status == HTTP_FORBIDDEN){
                    errorMsg = "账号或密码错误";
                }else {
                    errorMsg = "登录失败：" + (e.getMessage() != null ? e.getMessage() : "HTTP " + status);
                }
            } catch (Exception e) {
                e.printStackTrace();
                errorMsg = "登录失败：无法连接服务器，请检查地址和网络";
            }
            boolean finalSuccess = success;
            String finalErrorMsg = errorMsg;
            this.runOnUiThread(() -> {
                setLoginLoading(false);
                if(finalSuccess){
                    showContentPage();
                }else {
                    Toast.makeText(this, finalErrorMsg, Toast.LENGTH_LONG).show();
                }
            });
        });
    }

    private void setLoginLoading(boolean loading){
        loginBtn.setEnabled(!loading);
        loginBtn.setText(loading ? "登录中..." : "确定");
    }

    private void showContentPage(){
        setContentView(R.layout.activity_content);
        contentMode = true;
        searchInput = findViewById(R.id.searchInput);
        searchClearBtn = findViewById(R.id.searchClearBtn);
        fileRecyclerView = findViewById(R.id.fileRecyclerView);
        loadingMask = findViewById(R.id.loadingMask);
        fileListAdapter = new FileListAdapter();
        LinearLayoutManager layoutManager = new LinearLayoutManager(this);
        // 禁用 GapWorker 预取，避免异步 diff 更新时 prefetch 越界崩溃
        layoutManager.setItemPrefetchEnabled(false);
        fileRecyclerView.setLayoutManager(layoutManager);
        fileRecyclerView.setAdapter(fileListAdapter);
        initSearch();
        contentController = ContentController.getInstance(this, this);
        clearSearch();
        contentController.list();
    }

    private void initSearch(){
        searchClearBtn.setOnClickListener(v -> clearSearch());
        searchInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                searchClearBtn.setVisibility(s.length() > 0 ? View.VISIBLE : View.GONE);
                if(s.length() == 0){
                    searchHandler.removeCallbacks(searchTask);
                    fileListAdapter.submitList(new ArrayList<>(fullListCache));
                    return;
                }
                searchHandler.removeCallbacks(searchTask);
                searchHandler.postDelayed(searchTask, SEARCH_DEBOUNCE_MILLS);
            }
        });
    }

    private final Runnable searchTask = new Runnable() {
        @Override
        public void run() {
            String keyword = searchInput.getText().toString().trim().toUpperCase(Locale.ROOT);
            if(keyword.isEmpty()){
                fileListAdapter.submitList(new ArrayList<>(fullListCache));
                return;
            }
            List<RemoteFileInfo> filtered = new ArrayList<>();
            for (RemoteFileInfo info : fullListCache) {
                if(info.getName() != null && info.getName().toUpperCase(Locale.ROOT).contains(keyword)){
                    filtered.add(info);
                }
            }
            fileListAdapter.submitList(filtered);
        }
    };

    private void clearSearch(){
        searchHandler.removeCallbacks(searchTask);
        searchInput.setText("");
        searchClearBtn.setVisibility(View.GONE);
    }

    private class FileListAdapter extends ListAdapter<RemoteFileInfo, FileListAdapter.VH> {

        FileListAdapter(){
            super(new DiffUtil.ItemCallback<RemoteFileInfo>() {
                @Override
                public boolean areItemsTheSame(RemoteFileInfo oldItem, RemoteFileInfo newItem) {
                    return oldItem.getRelativePath() == null ? newItem.getRelativePath() == null
                            : oldItem.getRelativePath().equals(newItem.getRelativePath());
                }

                @Override
                public boolean areContentsTheSame(RemoteFileInfo oldItem, RemoteFileInfo newItem) {
                    return oldItem.isDir() == newItem.isDir()
                            && oldItem.getContentLength() == newItem.getContentLength()
                            && oldItem.getIndexInParent() == newItem.getIndexInParent()
                            && (oldItem.getName() == null ? newItem.getName() == null : oldItem.getName().equals(newItem.getName()));
                }
            });
        }

        @Override
        public VH onCreateViewHolder(android.view.ViewGroup parent, int viewType) {
            View view = getLayoutInflater().inflate(R.layout.item_file_list, parent, false);
            return new VH(view);
        }

        @Override
        public void onBindViewHolder(VH holder, int position) {
            RemoteFileInfo info = getItem(position);
            holder.idxBadge.setText(String.valueOf(info.getIndexInParent()));
            holder.fileName.setText(info.getName());
            holder.fileName.setTypeface(holder.fileName.getTypeface(), info.isDir() ? Typeface.BOLD : Typeface.NORMAL);
            if(info.isDir()){
                holder.typeTag.setText("目录");
                holder.typeTag.setBackgroundResource(R.drawable.type_tag_dir_bg);
                holder.typeTag.setTextColor(0xFF1565C0);
                holder.operateBtn.setText("🔄");
                holder.operateBtn.setBackgroundResource(R.drawable.operate_refresh_bg);
            }else {
                holder.typeTag.setText("文件");
                holder.typeTag.setBackgroundResource(R.drawable.type_tag_file_bg);
                holder.typeTag.setTextColor(0xFF2E7D32);
                holder.operateBtn.setText("▶");
                holder.operateBtn.setBackgroundResource(R.drawable.operate_play_bg);
            }
            holder.fileMeta.setText(formatFileMeta(info));
            holder.itemView.setOnClickListener(v -> onFileItemClick(info));
            holder.operateBtn.setOnClickListener(v -> onFileOperateClick(info));
        }

        class VH extends RecyclerView.ViewHolder {
            TextView idxBadge;
            TextView fileName;
            TextView operateBtn;
            TextView typeTag;
            TextView fileMeta;

            VH(View itemView) {
                super(itemView);
                idxBadge = itemView.findViewById(R.id.idxBadge);
                fileName = itemView.findViewById(R.id.fileName);
                operateBtn = itemView.findViewById(R.id.operateBtn);
                typeTag = itemView.findViewById(R.id.typeTag);
                fileMeta = itemView.findViewById(R.id.fileMeta);
            }
        }
    }

    private void onFileItemClick(RemoteFileInfo info){
        if(info.isDir()){
            clearSearch();
            contentController.setCurrentPath(info.getRelativePath(), true);
        }else {
            contentController.showPlay(info.getRelativePath());
        }
    }

    private void onFileOperateClick(RemoteFileInfo info){
        if(info.isDir()){
            clearSearch();
            contentController.refresh(info.getRelativePath());
        }else {
            contentController.showPlay(info.getRelativePath());
        }
    }

    private String formatFileMeta(RemoteFileInfo info){
        String sizeStr = formatFileSize(info.getContentLength());
        if(info.getCreated() != null){
            return sizeStr + " · " + DateUtils.getDateString(info.getCreated());
        }
        return sizeStr;
    }

    private static String formatFileSize(long size){
        if(size < 0){
            return "-";
        }
        if(size < 1024){
            return size + "B";
        }
        if(size < 1024 * 1024){
            return String.format(Locale.ROOT, "%.1fKB", size / 1024.0);
        }
        if(size < 1024 * 1024 * 1024){
            return String.format(Locale.ROOT, "%.1fMB", size / 1024.0 / 1024.0);
        }
        return String.format(Locale.ROOT, "%.1fGB", size / 1024.0 / 1024.0 / 1024.0);
    }

    @Override
    public void onListReady(List<RemoteFileInfo> list) {
        fullListCache.clear();
        fullListCache.addAll(list);
        fileListAdapter.submitList(new ArrayList<>(fullListCache));
        loadingMask.setVisibility(View.GONE);
    }

    @Override
    public void onListError(String error) {
        loadingMask.setVisibility(View.GONE);
        Toast.makeText(this, error != null ? error : "列表加载失败", Toast.LENGTH_LONG).show();
    }

    @Override
    public void onLoading(boolean loading) {
        loadingMask.setVisibility(loading ? View.VISIBLE : View.GONE);
    }

    @Override
    public void onPlayPreparing(String fileName) {
        showPlayDialog();
        dialogFileName.setText(fileName != null ? "加载中... " + fileName : "加载中...");
        localNetSection.setVisibility(View.GONE);
        currentPlayRemoteUrl = null;
        currentPlayFileName = fileName;
        deviceTimeoutShown = false;
        deviceAdapter.reset();
        setDeviceEmptyText("搜索投屏设备中...");
        deviceTimeoutHandler.removeCallbacks(deviceTimeoutTask);
        deviceTimeoutHandler.postDelayed(deviceTimeoutTask, DEVICE_TIMEOUT_MILLS);
    }

    @Override
    public void onPlayReady(String remoteUrl, String fileName, String localUrl) {
        currentPlayRemoteUrl = remoteUrl;
        currentPlayFileName = fileName;
        dialogFileName.setText(fileName);
        if(localUrl != null && !localUrl.isEmpty()){
            localNetUrl.setText(localUrl);
            localNetSection.setVisibility(View.VISIBLE);
        }else {
            localNetSection.setVisibility(View.GONE);
        }
    }

    @Override
    public void onDevicesChanged(List<String> deviceNames) {
        if(deviceAdapter == null){
            return;
        }
        List<String> names = deviceNames != null ? deviceNames : new ArrayList<>();
        deviceAdapter.submitList(names);
        if(names.isEmpty()){
            deviceRecyclerView.setVisibility(View.GONE);
            deviceEmptyText.setVisibility(View.VISIBLE);
            // 10s 超时后空列表轮询不再覆盖"未发现投屏设备"文案
            if(!deviceTimeoutShown){
                setDeviceEmptyText("搜索投屏设备中...");
            }
        }else {
            deviceTimeoutHandler.removeCallbacks(deviceTimeoutTask);
            deviceTimeoutShown = false;
            deviceRecyclerView.setVisibility(View.VISIBLE);
            deviceEmptyText.setVisibility(View.GONE);
        }
    }

    @Override
    public void onCastResult(boolean success) {
        deviceAdapter.applyCastResult(success);
    }

    private final Runnable deviceTimeoutTask = new Runnable() {
        @Override
        public void run() {
            if(deviceAdapter.getItemCount() == 0){
                deviceTimeoutShown = true;
                setDeviceEmptyText("未发现投屏设备");
            }
        }
    };

    private void setDeviceEmptyText(String text){
        if(deviceEmptyText != null){
            deviceEmptyText.setText(text);
        }
    }

    private void showPlayDialog(){
        if(playDialog == null){
            playDialog = new Dialog(this);
            playDialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
            playDialog.setCancelable(false);
            playDialog.setContentView(R.layout.dialog_play);
            Window window = playDialog.getWindow();
            if(window != null){
                window.setBackgroundDrawableResource(R.drawable.dialog_bg);
                window.setDimAmount(0.4f);
                WindowManager.LayoutParams lp = window.getAttributes();
                lp.width = (int) (getResources().getDisplayMetrics().widthPixels * 0.85f);
                window.setAttributes(lp);
            }
            dialogFileName = playDialog.findViewById(R.id.dialogFileName);
            localNetSection = playDialog.findViewById(R.id.localNetSection);
            localNetUrl = playDialog.findViewById(R.id.localNetUrl);
            copyUrlBtn = playDialog.findViewById(R.id.copyUrlBtn);
            deviceRecyclerView = playDialog.findViewById(R.id.deviceRecyclerView);
            deviceEmptyText = playDialog.findViewById(R.id.deviceEmptyText);
            deviceAdapter = new DeviceAdapter();
            GridLayoutManager gridLayoutManager = new GridLayoutManager(this, 3);
            // 设备列表 2s 轮询频繁刷新，禁用预取避免 prefetch 越界崩溃
            gridLayoutManager.setItemPrefetchEnabled(false);
            deviceRecyclerView.setLayoutManager(gridLayoutManager);
            deviceRecyclerView.setAdapter(deviceAdapter);
            copyUrlBtn.setOnClickListener(v -> copyLocalUrl());
            // 对齐 HTML target="_blank"：点击链接用系统浏览器打开
            localNetUrl.setOnClickListener(v -> {
                String url = localNetUrl.getText().toString();
                if(!url.isEmpty()){
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                    } catch (Exception e) {
                        e.printStackTrace();
                        Toast.makeText(this, "无法打开该地址", Toast.LENGTH_LONG).show();
                    }
                }
            });
            playDialog.findViewById(R.id.dialogCloseBtn).setOnClickListener(v -> closePlayDialog());
        }
        playDialog.show();
    }

    private void closePlayDialog(){
        deviceTimeoutHandler.removeCallbacks(deviceTimeoutTask);
        if(playDialog != null){
            playDialog.dismiss();
        }
        contentController.closePlay();
    }

    private void copyLocalUrl(){
        String url = localNetUrl.getText().toString();
        if(url.isEmpty()){
            return;
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText("localUrl", url));
        copyUrlBtn.setText("已复制");
        copyUrlBtn.setTextColor(0xFF2E7D32);
        copyUrlBtn.postDelayed(() -> {
            copyUrlBtn.setText("复制链接");
            copyUrlBtn.setTextColor(0xFF666666);
        }, CAST_RESULT_RESTORE_MILLS);
    }

    private class DeviceAdapter extends RecyclerView.Adapter<DeviceAdapter.VH> {
        private final List<String> devices = new ArrayList<>();
        private final Map<String, String> chipTextOverrides = new HashMap<>();

        void submitList(List<String> list){
            devices.clear();
            devices.addAll(list);
            notifyDataSetChanged();
        }

        void reset(){
            devices.clear();
            chipTextOverrides.clear();
            notifyDataSetChanged();
        }

        void applyCastResult(boolean success){
            String resultText = success ? "投屏成功" : "投屏失败";
            for (Map.Entry<String, String> entry : chipTextOverrides.entrySet()) {
                if(CASTING_TEXT.equals(entry.getValue())){
                    entry.setValue(resultText);
                }
            }
            notifyDataSetChanged();
            deviceRecyclerView.postDelayed(() -> {
                chipTextOverrides.clear();
                notifyDataSetChanged();
            }, CAST_RESULT_RESTORE_MILLS);
        }

        @Override
        public VH onCreateViewHolder(android.view.ViewGroup parent, int viewType) {
            TextView chip = new TextView(MainActivity.this);
            chip.setBackgroundResource(R.drawable.device_chip_bg);
            chip.setTextColor(0xFF4A90D9);
            chip.setTextSize(13);
            chip.setPadding(dp(12), dp(6), dp(12), dp(6));
            return new VH(chip);
        }

        @Override
        public void onBindViewHolder(VH holder, int position) {
            String name = devices.get(position);
            String override = chipTextOverrides.get(name);
            holder.chip.setText(override != null ? override : name);
            holder.chip.setOnClickListener(v -> onDeviceClick(name));
        }

        @Override
        public int getItemCount() {
            return devices.size();
        }

        class VH extends RecyclerView.ViewHolder {
            TextView chip;

            VH(View itemView) {
                super(itemView);
                chip = (TextView) itemView;
            }
        }
    }

    private static final String CASTING_TEXT = "⏳ 正在投屏...";

    private int dp(int value){
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    private void onDeviceClick(String deviceName){
        if(currentPlayRemoteUrl == null || "error".equals(currentPlayRemoteUrl)){
            Toast.makeText(this, "播放地址获取失败，无法投屏", Toast.LENGTH_LONG).show();
            return;
        }
        deviceAdapter.chipTextOverrides.put(deviceName, CASTING_TEXT);
        deviceAdapter.notifyDataSetChanged();
        contentController.pushToDevice(deviceName, currentPlayRemoteUrl, currentPlayFileName);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if(contentController != null){
            contentController.cleanup();
        }
        DLNAUtil.stopSearch(this, true);
    }

    AtomicLong lastBackTime = new AtomicLong(System.currentTimeMillis());
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if(!contentMode){
            return super.onKeyDown(keyCode, event);
        }
        if(keyCode == KeyEvent.KEYCODE_BACK){
            if(contentController == null){
                return super.onKeyDown(keyCode, event);
            }
            //弹窗打开时拦截返回键
            if(contentController.isInPlayDialog()){
                return true;
            }
            if(contentController.isRootPath()){
                if(System.currentTimeMillis() - lastBackTime.get() > 800){
                    Toast.makeText(getApplicationContext(), "双击退出",Toast.LENGTH_SHORT).show();
                    lastBackTime.set(System.currentTimeMillis());
                    return true;
                }else {
                    return super.onKeyDown(keyCode, event);
                }
            }else {
                clearSearch();
                contentController.listParent();
                return true;
            }
        }
        return super.onKeyDown(keyCode, event);
    }
}
