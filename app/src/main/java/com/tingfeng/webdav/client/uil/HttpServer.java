package com.tingfeng.webdav.client.uil;

import cn.hutool.core.io.FileUtil;
import cn.hutool.core.io.IoUtil;
import cn.hutool.core.io.StreamProgress;
import cn.hutool.core.thread.ThreadUtil;
import cn.hutool.extra.qrcode.QrCodeUtil;
import cn.hutool.extra.qrcode.QrConfig;
import cn.hutool.http.ContentType;
import cn.hutool.http.HttpStatus;
import cn.hutool.http.HttpUtil;
import cn.hutool.http.server.HttpServerRequest;
import cn.hutool.http.server.HttpServerResponse;
import cn.hutool.http.server.SimpleServer;
import com.tingfeng.util.java.base.common.utils.string.StringUtils;
import com.tingfeng.webdav.client.bean.StreamInfo;
import com.tingfeng.webdav.client.bean.StreamReadParam;
import com.tingfeng.webdav.client.support.MyMouseListener;
import lombok.extern.slf4j.Slf4j;
import org.fourthline.cling.model.meta.Device;
import org.fourthline.cling.model.meta.DeviceDetails;

import javax.swing.*;
import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.awt.event.MouseEvent;
import java.awt.event.WindowEvent;
import java.awt.event.WindowListener;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Function;

@Slf4j
public class HttpServer {

    static final int BUFFER_SIZE = 81920;
    private static SimpleServer simpleServer;
    public static void main(String[] args) throws FileNotFoundException {
        /*File file = new File("F:\\videos\\tv_series\\知否2018-78集4k/知否知否应是绿肥红瘦.2018.S01E04.mp4");
        new FileInputStream(file);*/
        //startServer();
        showUrlDialog("https://www.baidu.com",null);
        //showUrlDialog2("https://www.baidu.com",null);
    }

    public static SimpleServer startServer(Function<StreamReadParam, StreamInfo> inputStreamCallback, String fileName, Consumer<WindowEvent> closeEvent){
        //URLEncoder.encode(file.getName(),"")
        String fileMapName = String.format("/%s.%s", System.currentTimeMillis(), FileUtil.extName(fileName));
        if(simpleServer != null){
            return null;
        }
        simpleServer = HttpUtil.createServer(8888)
                .setExecutor(Executors.newFixedThreadPool(6))
                .addAction(fileMapName, (req, response) -> {
                    try {
                        OutputStream outputStream = response.getHttpExchange().getResponseBody();
                        partDownFile(req, response, inputStreamCallback, outputStream);
                    } catch (Exception e) {
                        e.printStackTrace();
                    }
                });
        simpleServer.start();
        String url = String.format(String.format("http://%s:8888", IpUtil.getLocalIpV4()) + fileMapName);
        showUrlDialog(url, e -> {
            simpleServer.getRawServer().stop(1);
            simpleServer = null;
        });
        return simpleServer;
    }

    public static void showUrlDialog(String url,Consumer<WindowEvent> windowCloseEventHandler){
        JFrame jFrame = new JFrame();
        String title = "扫码/左键点击浏览,右键点击复制";
        jFrame.setTitle(title);
        jFrame.setBounds(400, 400, 450, 550);
        JPanel jPanel =new JPanel();
        BoxLayout boxLayout = new BoxLayout(jPanel, BoxLayout.Y_AXIS);
        jPanel.setLayout(boxLayout);
        jPanel.setAlignmentX(Component.LEFT_ALIGNMENT);
        jPanel.setSize(450,650);
        jPanel.setMaximumSize(new Dimension(440,650));
        jPanel.setBorder(BorderFactory.createEmptyBorder(0,10,0,0));
        jFrame.add(jPanel);

        //超链接
        final JLabel linkField = new JLabel(url);
        linkField.setSize(450,40);
        linkField.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        linkField.setForeground(Color.BLUE);
        linkField.addMouseListener(new MyMouseListener() {
            @Override
            public void mouseClicked(MouseEvent e) {
                try {
                    if (e.getButton() == MouseEvent.BUTTON1) { // 如果是左键点击
                        Desktop.getDesktop().browse(new URI(linkField.getText()));
                    } else if (e.getButton() == MouseEvent.BUTTON3) { // 如果是右键点击
                        String text = linkField.getText(); // 获取选中的文本
                        if (text != null && !text.isEmpty()) {
                            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(text), null);
                        }
                    }
                } catch (IOException ex) {
                    throw new RuntimeException(ex);
                } catch (URISyntaxException ex) {
                    throw new RuntimeException(ex);
                }
            }
        });
        linkField.setAlignmentX(Component.LEFT_ALIGNMENT);
        jPanel.add(linkField);
        //投屏地址:
        /*JPanel mrJPanel = new JPanel();
        mrJPanel.setSize(450, 100);

        GridLayout mrLayout = new GridLayout(0, 3);
        mrLayout.setHgap(10);
        mrLayout.setVgap(10);

        mrJPanel.setLayout(mrLayout);
        mrJPanel.add(new JLabel("投屏"));
        mrJPanel.add(new JButton("按钮-B"));
        mrJPanel.add(new JButton("按钮-C"));
        mrJPanel.add(new JButton("按钮-D"));
        mrJPanel.add(new JButton("按钮-E"));
        jFrame.add(mrJPanel);*/

        final JLabel tvShow = new JLabel("投屏:");
        tvShow.setSize(450,40);
        tvShow.setForeground(Color.BLACK);
        tvShow.setAlignmentX(Component.LEFT_ALIGNMENT);
        tvShow.setHorizontalTextPosition(0);
        jPanel.add(tvShow);

        //展示个隔DLNA 的media render
        JPanel mrJPanel = new JPanel();
        //mrJPanel.setSize(300,40);
        mrJPanel.setMaximumSize(new Dimension(380,100));
        mrJPanel.setAlignmentX(Component.LEFT_ALIGNMENT);
        FlowLayout mrFlowLayout = new FlowLayout();
        mrFlowLayout.setAlignment(FlowLayout.LEFT);
        mrFlowLayout.setHgap(15);
        mrFlowLayout.setVgap(5);
        mrJPanel.setLayout(mrFlowLayout);
        //Map<String, Device> deviceNameMap = new HashMap<>();
        addTvLables(DLNAUtil.getCurrentDevices(), url, mrJPanel);
        jPanel.add(mrJPanel);
        DLNAUtil.setDevicesConsumer(devices -> {
            jPanel.removeAll();
            addTvLables(devices, url, mrJPanel);
        });

        /*final JLabel renders = new JLabel("投屏");
        linkField.setSize(350,100);
        linkField.setForeground(Color.BLACK);
        jFrame.add(tvShow);*/

        QrConfig config = new QrConfig(350, 350);
        // 设置边距，即二维码和背景之间的边距
        config.setMargin(3);
        // 设置前景色，即二维码颜色（青色）
        config.setForeColor(Color.BLACK);
        // 设置背景色（灰色）
        config.setBackColor(Color.WHITE);

        // 生成二维码到文件，也可以到流
        BufferedImage qrCode = QrCodeUtil.generate(url, config);
        ImageIcon img = new ImageIcon(qrCode);
        JLabel qrCodeJLabel = new JLabel(img);
        qrCodeJLabel.setAlignmentX(Component.LEFT_ALIGNMENT);
        jPanel.add(qrCodeJLabel);

        jFrame.setVisible(true);
        jFrame.setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
        jFrame.addWindowListener(new WindowListener() {
            @Override
            public void windowOpened(WindowEvent e) {

            }

            @Override
            public void windowClosing(WindowEvent e) {
                if(null != windowCloseEventHandler) {
                    windowCloseEventHandler.accept(e);
                }
            }

            @Override
            public void windowClosed(WindowEvent e) {

            }

            @Override
            public void windowIconified(WindowEvent e) {

            }

            @Override
            public void windowDeiconified(WindowEvent e) {

            }

            @Override
            public void windowActivated(WindowEvent e) {

            }

            @Override
            public void windowDeactivated(WindowEvent e) {

            }
        });
    }

    private static void addTvLables(List<Device> currentDevices,String url, JPanel mrJPanel) {
        for (Device currentDevice : currentDevices) {
            final JLabel mrNames = new JLabel(Optional.ofNullable(currentDevice).map(Device::getDetails)
                    .map(DeviceDetails::getFriendlyName).orElse(currentDevice.getDisplayString()));
            mrNames.setForeground(Color.BLUE);
            mrNames.setAlignmentX(Component.LEFT_ALIGNMENT);
            mrNames.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            mrNames.addMouseListener(new MyMouseListener() {
                @Override
                public void mouseClicked(MouseEvent e) {
                    if (e.getButton() == MouseEvent.BUTTON1) { // 如果是左键点击
                        mrNames.disable();
                        mrNames.setForeground(Color.GRAY);
                        DLNAUtil.push(currentDevice, url, ok -> {
                            mrNames.setForeground(Color.BLUE);
                            mrNames.enable();
                        });
                    }
                }
            });
            mrJPanel.add(mrNames);
        }
    }

    public static void partDownFile(HttpServerRequest request,HttpServerResponse response,Function<StreamReadParam, StreamInfo> inputStreamCallback, OutputStream outputStream){
        String range = request.getHeaders().getFirst("Range");
        partDownFile(response, inputStreamCallback, range, outputStream);
    }

    /**
     * 分片断点续传下载
     * 请求转发到一个指定的文件，就像浏览器直接访问这个文件一样，如果遇到浏览器不认识的文件类型，则会下载它，支持断点续传。
     * 当isAttachment为true时会有下载提示框
     * 参见HTTP 协议 https://blog.csdn.net/hj520wj/article/details/46473921
     * @param response     (响应)
     * @throws Exception (异常)
     */
    public static void partDownFile(HttpServerResponse response, Function<StreamReadParam, StreamInfo> inputStreamCallback, String range, OutputStream outputStream){

        Long reqStart = null;
        Long reqEnd = null;
        //获取开始和结束大小
        if (range != null && range.length() > 0) {
            range = range.toLowerCase();
            //去除字符串中所有的不可见字符
            range = range.replaceAll("\\s*", "");
            //bytes=100
            if (range.contains("bytes=")) {
                if (range.contains("-")) {
                    String a = range.substring(6, range.indexOf("-"));
                    reqStart = Long.parseLong(a);
                    if (range.charAt(range.length() - 1) != '-') {
                        String b = range.substring(range.indexOf("-") + 1);
                        long endValue = Long.parseLong(b);
                        if(endValue >= reqStart) {
                            reqEnd = endValue;
                        }
                    }
                } else {
                    String a = range.substring(6);
                    reqStart = Long.parseLong(a);
                }
            }
        }
        if(reqStart != null && reqStart < 0){
            reqStart = 0L;
        }
        StreamReadParam streamReadParam = new StreamReadParam();
        streamReadParam.setStart(reqStart);
        streamReadParam.setEnd(reqEnd);
        StreamInfo streamInfo = inputStreamCallback.apply(streamReadParam);
        Long start = Optional.ofNullable(reqStart).orElse(0L);
        Long end = reqEnd;
        long length = streamInfo.getTotalLength();
        //end = Math.min(end, start + length - 1);
        boolean isCommonDownload = StringUtils.isEmpty(range) ||  !range.contains("bytes=") || !range.contains("-");
        long contentLength = streamInfo.getContentLength();
        response.setHeader("Accept-Ranges", "bytes");
        String respRange = "";
        respRange = String.format("bytes %s-%s/%s", start, end, length);
        if(end == null){
            respRange = String.format("bytes %s-%s/%s", start,length - 1, length);
        }
        response.setHeader("Content-Range", respRange);
        response.setContentLength(contentLength);
        //response.setHeader("status", HttpStatus.HTTP_PARTIAL + "");
        response.setContentType(MimeType.getTypeByPath(streamInfo.getFilePathOrName(),ContentType.OCTET_STREAM.toString()));
        try {
            if(isCommonDownload || contentLength == 0){
                response.send(HttpStatus.HTTP_OK, length);
                //response.setHeader("Status Code", HttpStatus.HTTP_OK + "");
            }else {
                response.send(HttpStatus.HTTP_PARTIAL, contentLength);
                //response.setHeader("Status Code", HttpStatus.HTTP_PARTIAL + "");
                //writeFileToOutStream(file,outputStream,start,end);
            }
            try(InputStream inputStream = streamInfo.getInputStream()){
                IoUtil.copy(inputStream, outputStream, BUFFER_SIZE, new StreamProgress() {
                    @Override
                    public void start() {

                    }

                    @Override
                    public void progress(long total, long progressSize) {
                        //限速
                        if(total % 10240 == 0){
                            ThreadUtil.sleep(1);
                        }
                    }

                    @Override
                    public void finish() {

                    }
                });
            }
        } catch (Exception e) {
            //如果不是客户端终止的连接
            if(!(e instanceof IOException)){
                response.setHeader("status", HttpStatus.HTTP_NOT_FOUND + "");
                log.error("文件服务器异常",e);
            }
        }
    }

    public static void writeFileToOutStream(File file, OutputStream outputStream, long rangeStartIndex, long rangeEndIndex) throws IOException {
        //数据传输
        InputStream in = null;
        OutputStream out = outputStream;
        long contentLength = rangeEndIndex - rangeStartIndex + 1;
        try {
            in = new FileInputStream(file);
            long len, remain = contentLength;
            byte[] buffer = new byte[contentLength > BUFFER_SIZE ? BUFFER_SIZE: (int) (contentLength + 1)];
            long plan = rangeStartIndex;
            while (plan > 0) {
                plan -= in.skip(plan);
            }
            while ((len = in.read(buffer)) != -1 && remain > 0) {
                int writeLen = (int) (remain < len ? remain : len);
                out.write(buffer, 0, writeLen);
                remain -= len;
            }
        } finally {
            try {
                if(in != null) {
                    in.close();
                }
                if(out != null){
                    out.close();
                }
            } catch (Exception e) {
                if(e.getMessage().contains("insufficient bytes written to stream")){
                    System.out.println("客户端关闭流");
                }
                e.printStackTrace();
            }
        }
    }
}
