import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import com.github.anastaciocintra.escpos.EscPos;
import com.github.anastaciocintra.escpos.EscPosConst;
import com.github.anastaciocintra.escpos.Style;
import com.github.anastaciocintra.escpos.barcode.BarCode;
import com.github.anastaciocintra.escpos.barcode.QRCode;
import java.awt.AWTException;
import java.awt.BorderLayout;
import java.awt.Desktop;
import java.awt.FlowLayout;
import java.awt.GraphicsEnvironment;
import java.awt.Image;
import java.awt.MenuItem;
import java.awt.PopupMenu;
import java.awt.SystemTray;
import java.awt.TrayIcon;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ByteArrayInputStream;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.print.Doc;
import javax.print.DocFlavor;
import javax.print.DocPrintJob;
import javax.print.PrintService;
import javax.print.PrintServiceLookup;
import javax.print.SimpleDoc;
import javax.print.attribute.PrintServiceAttributeSet;
import javax.print.attribute.standard.PrinterIsAcceptingJobs;
import javax.print.attribute.standard.QueuedJobCount;
import javax.swing.JCheckBox;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.JTextField;

public class Main {
    private static final String HOST = "127.0.0.1";
    private static final int PORT = 5001;
    private static final Path APP_DATA_DIR = resolveAppDataDir();
    private static final Path SELECTED_PRINTER_FILE = APP_DATA_DIR.resolve("selected-printer.txt");
    private static final Path SETTINGS_FILE = APP_DATA_DIR.resolve("settings.properties");
    private static final Path TICKET_TEMPLATE_DIR = APP_DATA_DIR.resolve("ticket-templates");
    private static final List<String> BUILT_IN_TICKET_TEMPLATES = List.of("nota_venta", "factura");
    private static final Pattern TICKET_TEMPLATE_NAME = Pattern.compile("^[a-z0-9_-]{1,40}$");
    private static final int MAX_TEMPLATE_BYTES = 256 * 1024;
    private static final AtomicReference<String> selectedPrinter = new AtomicReference<>(loadSelectedPrinter());
    private static final AtomicReference<Settings> settingsRef = new AtomicReference<>(loadSettings());
    private static HttpServer server;
    private static TrayIcon trayIcon;
    private static MenuItem trayStatusItem;

    public static void main(String[] args) throws Exception {
        boolean noUi = false;
        for (String arg : args) {
            if ("--no-ui".equalsIgnoreCase(arg)) {
                noUi = true;
            }
        }

        boolean shouldStartService = noUi || settingsRef.get().startServiceOnLaunch;
        if (shouldStartService) {
            startHttpServer();
        }
        Runtime.getRuntime().addShutdownHook(new Thread(Main::stopHttpServer));

        if (!noUi && !GraphicsEnvironment.isHeadless()) {
            if (SystemTray.isSupported()) {
                SwingUtilities.invokeLater(() -> {
                    try {
                        installSystemTray();
                    } catch (Exception e) {
                        showDesktopUi();
                    }
                });
            } else {
                SwingUtilities.invokeLater(Main::showDesktopUi);
            }
        }
    }

    private static synchronized void startHttpServer() throws IOException {
        if (server != null) {
            return;
        }
        server = HttpServer.create(new InetSocketAddress(HOST, PORT), 0);
        server.createContext("/", new RootHandler());
        server.createContext("/health", new HealthHandler());
        server.createContext("/printers", new PrintersHandler());
        server.createContext("/printer/select", new SelectPrinterHandler());
        server.createContext("/queue", new QueueHandler());
        server.createContext("/label/brother/config", new BrotherLabelConfigHandler());
        server.createContext("/label/brother", new BrotherLabelHandler());
        server.createContext("/printer/config", new TicketConfigHandler());
        server.createContext("/printer/logo", new LogoHandler());
        server.createContext("/printer/templates", new TicketTemplateListHandler());
        server.createContext("/printer/template", new TicketTemplateHandler());
        server.createContext("/printer/template/preview", new TicketTemplatePreviewHandler());
        server.createContext("/printer", new PrintTicketHandler());
        server.setExecutor(null);
        server.start();
        System.out.println("Servicio listo en http://" + HOST + ":" + PORT);
        System.out.println("Impresora seleccionada: " + selectedPrinter.get());
        refreshTrayStatus();
    }

    private static synchronized void stopHttpServer() {
        if (server != null) {
            try {
                server.stop(0);
            } finally {
                server = null;
            }
        }
        refreshTrayStatus();
    }

    private static void updateSelectedPrinter(String name) {
        selectedPrinter.set(name);
        saveSelectedPrinter(name);
        refreshTrayStatus();
    }

    private static Path resolveAppDataDir() {
        String appData = System.getenv("APPDATA");
        Path base = (appData == null || appData.isBlank()) ? Paths.get(System.getProperty("user.home")) : Paths.get(appData);
        return base.resolve("TicketPrinter");
    }

    private static void ensureAppDataDir() {
        try {
            Files.createDirectories(APP_DATA_DIR);
        } catch (IOException e) {
            throw new RuntimeException("No se pudo crear directorio de configuracion: " + APP_DATA_DIR, e);
        }
    }

    private static void installSystemTray() throws AWTException {
        if (trayIcon != null) {
            return;
        }
        PopupMenu menu = new PopupMenu();

        trayStatusItem = new MenuItem("Servicio: " + (isServerRunning() ? "ACTIVO" : "DETENIDO"));
        trayStatusItem.setEnabled(false);
        menu.add(trayStatusItem);

        MenuItem startServiceItem = new MenuItem("Iniciar servicio");
        startServiceItem.addActionListener(e -> {
            try {
                startHttpServer();
                notifyTray("Servicio iniciado", "Endpoint activo en 127.0.0.1:5001");
            } catch (Exception ex) {
                notifyTray("Error", ex.getMessage());
            }
        });
        menu.add(startServiceItem);

        MenuItem stopServiceItem = new MenuItem("Detener servicio");
        stopServiceItem.addActionListener(e -> {
            stopHttpServer();
            notifyTray("Servicio detenido", "El endpoint local fue detenido.");
        });
        menu.add(stopServiceItem);

        menu.addSeparator();

        MenuItem openSelectorItem = new MenuItem("Seleccionar impresora");
        openSelectorItem.addActionListener(e -> SwingUtilities.invokeLater(Main::showDesktopUi));
        menu.add(openSelectorItem);

        MenuItem queueItem = new MenuItem("Mostrar cola de impresion");
        queueItem.addActionListener(e -> showPrintQueueDialog());
        menu.add(queueItem);

        MenuItem testPrintItem = new MenuItem("Enviar texto de prueba");
        testPrintItem.addActionListener(e -> sendTestPrint());
        menu.add(testPrintItem);

        menu.addSeparator();

        JCheckBox startupCheckbox = new JCheckBox("Iniciar app con Windows", settingsRef.get().startWithWindows);
        MenuItem startWithWindowsItem = new MenuItem("Configurar inicio con Windows...");
        startWithWindowsItem.addActionListener(e -> SwingUtilities.invokeLater(() -> {
            int choice = JOptionPane.showConfirmDialog(
                null,
                startupCheckbox,
                "Opciones de arranque",
                JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.PLAIN_MESSAGE
            );
            if (choice == JOptionPane.OK_OPTION) {
                boolean enabled = startupCheckbox.isSelected();
                try {
                    setStartWithWindows(enabled);
                    Settings s = settingsRef.get();
                    s.startWithWindows = enabled;
                    saveSettings(s);
                    notifyTray("Configuracion guardada", enabled ? "Iniciara con Windows." : "Ya no iniciara con Windows.");
                } catch (Exception ex) {
                    startupCheckbox.setSelected(!enabled);
                    notifyTray("Error", ex.getMessage());
                }
            }
        }));
        menu.add(startWithWindowsItem);

        JCheckBox launchServiceCheckbox = new JCheckBox("Iniciar servicio al arrancar app", settingsRef.get().startServiceOnLaunch);
        MenuItem serviceLaunchItem = new MenuItem("Configurar arranque del servicio...");
        serviceLaunchItem.addActionListener(e -> SwingUtilities.invokeLater(() -> {
            int choice = JOptionPane.showConfirmDialog(
                null,
                launchServiceCheckbox,
                "Opciones de arranque",
                JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.PLAIN_MESSAGE
            );
            if (choice == JOptionPane.OK_OPTION) {
                Settings s = settingsRef.get();
                s.startServiceOnLaunch = launchServiceCheckbox.isSelected();
                saveSettings(s);
                notifyTray("Configuracion guardada", "Arranque del servicio actualizado.");
            }
        }));
        menu.add(serviceLaunchItem);

        menu.addSeparator();

        MenuItem openWebItem = new MenuItem("Abrir UI web");
        openWebItem.addActionListener(e -> {
            try {
                if (Desktop.isDesktopSupported()) {
                    Desktop.getDesktop().browse(new URI("http://" + HOST + ":" + PORT + "/"));
                }
            } catch (Exception ex) {
                notifyTray("Error", ex.getMessage());
            }
        });
        menu.add(openWebItem);

        MenuItem exitItem = new MenuItem("Salir");
        exitItem.addActionListener(e -> {
            stopHttpServer();
            if (trayIcon != null) {
                SystemTray.getSystemTray().remove(trayIcon);
            }
            System.exit(0);
        });
        menu.add(exitItem);

        trayIcon = new TrayIcon(createTrayImage(), "PrinterPOS", menu);
        trayIcon.setImageAutoSize(true);
        trayIcon.addActionListener(e -> SwingUtilities.invokeLater(Main::showDesktopUi));
        SystemTray.getSystemTray().add(trayIcon);
        refreshTrayStatus();
        notifyTray("Ticket Printer listo", "Usa el icono del System Tray.");
    }

    private static Image createTrayImage() {
        BufferedImage image = new BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB);
        var graphics = image.createGraphics();
        graphics.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
        graphics.setColor(new java.awt.Color(0x156B4B));
        graphics.fillRoundRect(0, 0, 32, 32, 8, 8);
        graphics.setColor(java.awt.Color.WHITE);
        graphics.fillRect(8, 4, 16, 7);
        graphics.fillRoundRect(4, 11, 24, 13, 4, 4);
        graphics.setColor(new java.awt.Color(0x156B4B));
        graphics.fillRect(8, 19, 16, 10);
        graphics.setColor(java.awt.Color.WHITE);
        graphics.fillRect(10, 20, 12, 8);
        graphics.setColor(new java.awt.Color(0x156B4B));
        graphics.fillOval(23, 14, 2, 2);
        graphics.drawLine(12, 23, 20, 23);
        graphics.drawLine(12, 25, 20, 25);
        graphics.dispose();
        return image;
    }

    private static void notifyTray(String title, String message) {
        if (trayIcon != null) {
            trayIcon.displayMessage(title, message, TrayIcon.MessageType.INFO);
        }
    }

    private static synchronized void refreshTrayStatus() {
        if (trayStatusItem != null) {
            String serviceState = isServerRunning() ? "ACTIVO" : "DETENIDO";
            String printer = selectedPrinter.get();
            if (printer == null || printer.isBlank()) {
                printer = "sin seleccionar";
            }
            trayStatusItem.setLabel("Servicio: " + serviceState + " | Impresora: " + printer);
        }
    }

    private static boolean isServerRunning() {
        return server != null;
    }

    private static void showDesktopUi() {
        JFrame frame = new JFrame("PrinterPOS · Configuración");
        frame.setIconImage(createTrayImage());
        frame.setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
        frame.setSize(720, 340);
        frame.setLocationRelativeTo(null);

        JLabel endpointLabel = new JLabel("Endpoint: http://" + HOST + ":" + PORT + "/printer");
        JLabel statusLabel = new JLabel("Servicio HTTP: " + (isServerRunning() ? "ACTIVO" : "DETENIDO"));
        JLabel selectedLabel = new JLabel("Impresora seleccionada: " + selectedPrinter.get());
        JComboBox<String> printersCombo = new JComboBox<>();
        JLabel labelPrinterLabel = new JLabel("Impresora de etiquetas: " + asString(settingsRef.get().labelPrinterName, ""));
        JComboBox<String> labelPrintersCombo = new JComboBox<>();
        JTextField labelTemplateDirField = new JTextField(asString(settingsRef.get().labelTemplateDir, defaultLabelTemplateDir().toString()));

        JButton refreshButton = new JButton("Actualizar impresoras");
        refreshButton.addActionListener(e -> {
            loadPrintersIntoCombo(printersCombo);
            loadLabelPrintersIntoCombo(labelPrintersCombo);
        });

        JButton saveButton = new JButton("Guardar seleccion");
        saveButton.addActionListener(e -> {
            Object item = printersCombo.getSelectedItem();
            if (item == null) {
                JOptionPane.showMessageDialog(frame, "No hay impresora seleccionada.");
                return;
            }
            String name = String.valueOf(item);
            PrintService printer = findPrinterByName(name);
            if (printer == null) {
                JOptionPane.showMessageDialog(frame, "La impresora ya no existe.");
                return;
            }
            updateSelectedPrinter(printer.getName());
            selectedLabel.setText("Impresora seleccionada: " + printer.getName());
            JOptionPane.showMessageDialog(frame, "Impresora guardada.");
        });

        JButton openWebButton = new JButton("Abrir UI web");
        openWebButton.addActionListener(e -> {
            try {
                if (Desktop.isDesktopSupported()) {
                    Desktop.getDesktop().browse(new URI("http://" + HOST + ":" + PORT + "/"));
                }
            } catch (Exception ex) {
                JOptionPane.showMessageDialog(frame, "No se pudo abrir el navegador: " + ex.getMessage());
            }
        });

        JButton stopButton = new JButton("Detener servicio");
        stopButton.addActionListener(e -> {
            stopHttpServer();
            statusLabel.setText("Servicio HTTP: DETENIDO");
        });

        JButton startButton = new JButton("Iniciar servicio");
        startButton.addActionListener(e -> {
            try {
                startHttpServer();
                statusLabel.setText("Servicio HTTP: ACTIVO");
            } catch (IOException ex) {
                JOptionPane.showMessageDialog(frame, "No se pudo iniciar: " + ex.getMessage());
            }
        });

        JButton saveLabelButton = new JButton("Guardar etiquetas");
        saveLabelButton.addActionListener(e -> {
            Object item = labelPrintersCombo.getSelectedItem();
            if (item == null) {
                JOptionPane.showMessageDialog(frame, "No hay impresora de etiquetas seleccionada.");
                return;
            }
            String name = String.valueOf(item);
            PrintService printer = findPrinterByName(name);
            if (printer == null) {
                JOptionPane.showMessageDialog(frame, "La impresora de etiquetas ya no existe.");
                return;
            }
            Path templateDir = Paths.get(labelTemplateDirField.getText().trim()).toAbsolutePath().normalize();
            if (!Files.isDirectory(templateDir)) {
                JOptionPane.showMessageDialog(frame, "No existe la carpeta de plantillas: " + templateDir);
                return;
            }
            Settings s = settingsRef.get();
            s.labelPrinterName = printer.getName();
            s.labelTemplateDir = templateDir.toString();
            saveSettings(s);
            labelPrinterLabel.setText("Impresora de etiquetas: " + printer.getName());
            JOptionPane.showMessageDialog(frame, "Configuracion de etiquetas guardada.");
        });

        JPanel top = new JPanel(new BorderLayout());
        top.add(endpointLabel, BorderLayout.NORTH);
        top.add(statusLabel, BorderLayout.SOUTH);

        JPanel center = new JPanel(new BorderLayout());
        JPanel ticketPanel = new JPanel(new BorderLayout());
        ticketPanel.add(printersCombo, BorderLayout.NORTH);
        ticketPanel.add(selectedLabel, BorderLayout.SOUTH);
        JPanel labelPanel = new JPanel(new BorderLayout());
        labelPanel.add(labelPrintersCombo, BorderLayout.NORTH);
        labelPanel.add(labelTemplateDirField, BorderLayout.CENTER);
        labelPanel.add(labelPrinterLabel, BorderLayout.SOUTH);
        center.add(ticketPanel, BorderLayout.NORTH);
        center.add(labelPanel, BorderLayout.CENTER);

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEFT));
        buttons.add(refreshButton);
        buttons.add(saveButton);
        buttons.add(openWebButton);
        buttons.add(startButton);
        buttons.add(stopButton);
        buttons.add(saveLabelButton);

        frame.setLayout(new BorderLayout());
        frame.add(top, BorderLayout.NORTH);
        frame.add(center, BorderLayout.CENTER);
        frame.add(buttons, BorderLayout.SOUTH);

        loadPrintersIntoCombo(printersCombo);
        loadLabelPrintersIntoCombo(labelPrintersCombo);
        frame.setVisible(true);
    }

    private static void loadPrintersIntoCombo(JComboBox<String> combo) {
        combo.removeAllItems();
        for (String name : listPrinterNames()) {
            combo.addItem(name);
        }
        String selected = selectedPrinter.get();
        if (selected != null && !selected.isBlank()) {
            combo.setSelectedItem(selected);
        }
    }

    private static void loadLabelPrintersIntoCombo(JComboBox<String> combo) {
        combo.removeAllItems();
        for (String name : listPrinterNames()) {
            combo.addItem(name);
        }
        String selected = asString(settingsRef.get().labelPrinterName, "");
        if (!selected.isBlank()) {
            combo.setSelectedItem(selected);
        }
    }

    private static void sendTestPrint() {
        try {
            String selected = selectedPrinter.get();
            PrintService printer = findPrinterByName(selected);
            if (printer == null) {
                notifyTray("Sin impresora", "Selecciona una impresora primero.");
                return;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (EscPos escpos = new EscPos(out)) {
                escpos.initializePrinter();
                escpos.setCharsetName("Cp850");
                Style style = new Style().setJustification(EscPosConst.Justification.Left_Default).setBold(false);
                Style title = new Style().setFontSize(Style.FontSize._2, Style.FontSize._2).setJustification(EscPosConst.Justification.Center);
                Style subtitle = new Style(escpos.getStyle()).setBold(true).setUnderline(Style.Underline.OneDotThick);
                escpos.writeLF(title, "PRUEBA ESC/POS");
                escpos.writeLF(subtitle, "Servicio local activo");
                escpos.writeLF(style, "127.0.0.1:5001");
                escpos.writeLF(style, "----");
                escpos.writeLF(style, "Impresion OK");
                 escpos.feed(5);
                 escpos.cut(EscPos.CutMode.PART);
            }
            printEscPos(printer, out.toByteArray());
            notifyTray("Prueba enviada", "Se envio ticket de prueba a: " + printer.getName());
        } catch (Exception e) {
            notifyTray("Error de impresion", e.getMessage());
        }
    }

    private static void showPrintQueueDialog() {
        SwingUtilities.invokeLater(() -> {
            String selected = selectedPrinter.get();
            PrintService printer = findPrinterByName(selected);
            if (printer == null) {
                JOptionPane.showMessageDialog(null, "No hay impresora seleccionada.");
                return;
            }
            String info = getQueueSummary(printer);
            JOptionPane.showMessageDialog(null, info, "Cola de impresion", JOptionPane.INFORMATION_MESSAGE);
        });
    }

    private static String getQueueSummary(PrintService printer) {
        PrintServiceAttributeSet attrs = printer.getAttributes();
        QueuedJobCount queued = (QueuedJobCount) attrs.get(QueuedJobCount.class);
        PrinterIsAcceptingJobs accepting = (PrinterIsAcceptingJobs) attrs.get(PrinterIsAcceptingJobs.class);
        int queue = queued == null ? -1 : queued.getValue();
        String queueText = queue >= 0 ? String.valueOf(queue) : "No disponible";
        String acceptText = accepting == null ? "No disponible" : accepting.toString();
        return "Impresora: " + printer.getName() + "\nTrabajos en cola: " + queueText + "\nEstado: " + acceptText;
    }

    private static Settings loadSettings() {
        ensureAppDataDir();
        Settings settings = new Settings();
        settings.startServiceOnLaunch = true;
        settings.startWithWindows = false;
        settings.labelPrinterName = "";
        settings.labelTemplateDir = defaultLabelTemplateDir().toString();
        if (!Files.exists(SETTINGS_FILE)) {
            return settings;
        }
        try {
            Properties p = new Properties();
            p.load(Files.newBufferedReader(SETTINGS_FILE, StandardCharsets.UTF_8));
            settings.startServiceOnLaunch = Boolean.parseBoolean(p.getProperty("startServiceOnLaunch", "true"));
            settings.startWithWindows = Boolean.parseBoolean(p.getProperty("startWithWindows", "false"));
            settings.paperWidthMm = p.getProperty("paperWidthMm", "80").equals("58") ? 58 : 80;
            settings.charactersPerLine = clamp(asInt(p.getProperty("charactersPerLine"), settings.paperWidthMm == 58 ? 32 : 42), 24, 72);
            settings.printableWidthDots = clamp(asInt(p.getProperty("printableWidthDots"), settings.paperWidthMm == 58 ? 384 : 576), 128, settings.paperWidthMm == 58 ? 384 : 576);
            settings.printLogo = Boolean.parseBoolean(p.getProperty("printLogo", "true"));
            settings.companyFontSize = clamp(asInt(p.getProperty("companyFontSize"), 1), 1, 3);
            settings.companySpacing = clamp(asInt(p.getProperty("companySpacing"), 1), 0, 3);
            settings.labelPrinterName = p.getProperty("labelPrinterName", "");
            settings.labelTemplateDir = p.getProperty("labelTemplateDir", defaultLabelTemplateDir().toString());
            return settings;
        } catch (IOException e) {
            return settings;
        }
    }

    private static void saveSettings(Settings settings) {
        try {
            ensureAppDataDir();
            Properties p = new Properties();
            p.setProperty("startServiceOnLaunch", String.valueOf(settings.startServiceOnLaunch));
            p.setProperty("startWithWindows", String.valueOf(settings.startWithWindows));
            p.setProperty("paperWidthMm", String.valueOf(settings.paperWidthMm));
            p.setProperty("charactersPerLine", String.valueOf(settings.charactersPerLine));
            p.setProperty("printableWidthDots", String.valueOf(settings.printableWidthDots));
            p.setProperty("printLogo", String.valueOf(settings.printLogo));
            p.setProperty("companyFontSize", String.valueOf(settings.companyFontSize));
            p.setProperty("companySpacing", String.valueOf(settings.companySpacing));
            p.setProperty("labelPrinterName", asString(settings.labelPrinterName, ""));
            p.setProperty("labelTemplateDir", asString(settings.labelTemplateDir, defaultLabelTemplateDir().toString()));
            try (OutputStream os = Files.newOutputStream(SETTINGS_FILE)) {
                p.store(os, "Ticket Printer settings");
            }
            settingsRef.set(settings);
        } catch (IOException e) {
            throw new RuntimeException("No se pudo guardar settings", e);
        }
    }

    private static void setStartWithWindows(boolean enabled) throws IOException {
        String appData = System.getenv("APPDATA");
        if (appData == null || appData.isBlank()) {
            throw new IOException("No se encontro APPDATA.");
        }
        Path startupDir = Paths.get(appData, "Microsoft", "Windows", "Start Menu", "Programs", "Startup");
        Files.createDirectories(startupDir);
        Path cmdPath = startupDir.resolve("TicketPrinterServer.cmd");

        if (!enabled) {
            Files.deleteIfExists(cmdPath);
            return;
        }

        Path launchTarget = resolveLaunchTarget();
        String script;
        if (launchTarget.toString().toLowerCase(Locale.ROOT).endsWith(".exe")) {
            script = "@echo off\r\n" +
                "start \"\" \"" + launchTarget + "\"\r\n";
        } else {
            String javaw = Paths.get(System.getProperty("java.home"), "bin", "javaw.exe").toString();
            script = "@echo off\r\n" +
                "start \"\" \"" + javaw + "\" -jar \"" + launchTarget + "\"\r\n";
        }
        Files.writeString(cmdPath, script, StandardCharsets.UTF_8);
    }

    private static Path resolveLaunchTarget() throws IOException {
        String command = ProcessHandle.current().info().command().orElse("").trim();
        if (!command.isBlank()) {
            Path cmdPath = Paths.get(command);
            if (Files.exists(cmdPath) && command.toLowerCase(Locale.ROOT).endsWith(".exe")
                && !command.toLowerCase(Locale.ROOT).endsWith("java.exe")
                && !command.toLowerCase(Locale.ROOT).endsWith("javaw.exe")) {
                return cmdPath.toAbsolutePath().normalize();
            }
        }
        String classPath = System.getProperty("java.class.path", "");
        if (!classPath.isBlank()) {
            String first = classPath.split(";")[0].trim();
            if (!first.isBlank()) {
                Path jarPath = Paths.get(first);
                if (Files.exists(jarPath)) {
                    return jarPath.toAbsolutePath().normalize();
                }
            }
        }
        throw new IOException("No se pudo resolver ruta de arranque para inicio con Windows.");
    }

    static class Settings {
        boolean startServiceOnLaunch;
        boolean startWithWindows;
        String labelPrinterName;
        String labelTemplateDir;
        int paperWidthMm = 80;
        int charactersPerLine = 42;
        int printableWidthDots = 576;
        boolean printLogo = true;
        int companyFontSize = 1;
        int companySpacing = 1;
    }

    private static Map<String, Object> printBrotherBpacLabel(Map<String, Object> payload) throws Exception {
        Path templatePath = resolveBrotherTemplatePath(payload);
        if (!Files.exists(templatePath)) {
            throw new IllegalArgumentException("No existe la plantilla Brother: " + templatePath);
        }

        String printerName = asString(payload.get("printerName"), "").trim();
        if (printerName.isBlank()) {
            printerName = asString(settingsRef.get().labelPrinterName, "").trim();
        }
        if (printerName == null || printerName.isBlank()) {
            throw new IllegalArgumentException("Falta 'printerName' o configura la impresora de etiquetas en /label/brother/config.");
        }
        if (findPrinterByName(printerName) == null) {
            throw new IllegalArgumentException("Impresora de etiquetas no encontrada: " + printerName);
        }

        Object fieldsObject = payload.get("fields");
        if (fieldsObject == null) {
            fieldsObject = payload.get("objects");
        }
        if (!(fieldsObject instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("Falta 'fields' como objeto { \"NombreObjeto\": \"valor\" }.");
        }

        int copies = asInt(payload.get("copies"), 1);
        if (copies < 1) {
            throw new IllegalArgumentException("'copies' debe ser mayor o igual a 1.");
        }

        boolean ignoreMissingObjects = asBoolean(payload.get("ignoreMissingObjects"), false);
        Map<String, Object> command = new LinkedHashMap<>();
        command.put("templatePath", templatePath.toAbsolutePath().normalize().toString());
        command.put("printerName", printerName);
        command.put("copies", copies);
        command.put("ignoreMissingObjects", ignoreMissingObjects);
        command.put("fields", fieldsObject);

        ensureAppDataDir();
        Path scriptPath = ensureBrotherBpacScript();
        Path inputPath = Files.createTempFile(APP_DATA_DIR, "brother-label-", ".json");
        try {
            Files.writeString(inputPath, Json.stringify(command), StandardCharsets.UTF_8);
            ProcessBuilder pb = new ProcessBuilder(
                "powershell.exe",
                "-NoProfile",
                "-ExecutionPolicy",
                "Bypass",
                "-File",
                scriptPath.toString(),
                "-InputJsonPath",
                inputPath.toString()
            );
            pb.redirectErrorStream(true);
            Process process = pb.start();
            String stdout;
            try (InputStream out = process.getInputStream()) {
                stdout = new String(out.readAllBytes(), StandardCharsets.UTF_8).trim();
            }
            int exit = process.waitFor();
            if (exit != 0) {
                throw new IllegalStateException(stdout.isBlank() ? "Error ejecutando Brother b-PAC." : stdout);
            }

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("printer", printerName);
            result.put("templatePath", command.get("templatePath"));
            result.put("templateName", templatePath.getFileName().toString());
            result.put("copies", copies);
            result.put("sdk", "Brother b-PAC");
            result.put("output", stdout);
            return result;
        } finally {
            try {
                Files.deleteIfExists(inputPath);
            } catch (IOException ignored) {
            }
        }
    }

    private static Path resolveBrotherTemplatePath(Map<String, Object> payload) {
        String templatePath = asString(payload.get("templatePath"), "").trim();
        if (!templatePath.isBlank()) {
            return Paths.get(templatePath).toAbsolutePath().normalize();
        }

        String templateName = asString(payload.get("templateName"), "").trim();
        if (templateName.isBlank()) {
            templateName = asString(payload.get("template"), "").trim();
        }
        if (templateName.isBlank()) {
            throw new IllegalArgumentException("Falta 'templateName' o 'templatePath' para la etiqueta Brother.");
        }
        if (!templateName.toLowerCase(Locale.ROOT).endsWith(".lbx")) {
            templateName = templateName + ".lbx";
        }
        Path base = Paths.get(asString(settingsRef.get().labelTemplateDir, defaultLabelTemplateDir().toString()));
        Path resolved = base.resolve(templateName).normalize();
        if (!resolved.toAbsolutePath().startsWith(base.toAbsolutePath().normalize())) {
            throw new IllegalArgumentException("Nombre de plantilla invalido.");
        }
        return resolved;
    }

    private static Path defaultLabelTemplateDir() {
        Path common = Paths.get("C:\\Etiquetas");
        return Files.exists(common) ? common : APP_DATA_DIR.resolve("templates");
    }

    private static List<String> listBrotherTemplateNames() {
        List<String> names = new ArrayList<>();
        Path dir = Paths.get(asString(settingsRef.get().labelTemplateDir, defaultLabelTemplateDir().toString()));
        if (!Files.isDirectory(dir)) {
            return names;
        }
        try (var stream = Files.list(dir)) {
            stream
                .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".lbx"))
                .forEach(p -> names.add(p.getFileName().toString()));
        } catch (IOException ignored) {
        }
        return names;
    }

    private static Path ensureBrotherBpacScript() throws IOException {
        ensureAppDataDir();
        Path scriptPath = APP_DATA_DIR.resolve("brother-bpac-print.ps1");
        Files.writeString(scriptPath, brotherBpacScript(), StandardCharsets.UTF_8);
        return scriptPath;
    }

    private static String brotherBpacScript() {
        return """
param(
    [Parameter(Mandatory = $true)]
    [string] $InputJsonPath
)

$ErrorActionPreference = 'Stop'
$payload = Get-Content -Raw -Encoding UTF8 $InputJsonPath | ConvertFrom-Json

if (-not $payload.templatePath) {
    throw 'Falta templatePath.'
}
if (-not (Test-Path -LiteralPath $payload.templatePath)) {
    throw "No existe la plantilla: $($payload.templatePath)"
}
if (-not $payload.fields) {
    throw 'Falta fields.'
}

$doc = New-Object -ComObject bpac.Document
try {
    if (-not $doc.Open($payload.templatePath)) {
        throw "Brother b-PAC no pudo abrir la plantilla: $($payload.templatePath)"
    }

    if ($payload.printerName) {
        if (-not $doc.SetPrinter($payload.printerName, $true)) {
            throw "Brother b-PAC no pudo seleccionar la impresora: $($payload.printerName)"
        }
    }

    foreach ($property in $payload.fields.PSObject.Properties) {
        $object = $doc.GetObject($property.Name)
        if ($null -eq $object) {
            if ($payload.ignoreMissingObjects) {
                continue
            }
            throw "La plantilla no contiene el objeto: $($property.Name)"
        }
        $object.Text = [string] $property.Value
    }

    $copies = 1
    if ($payload.copies) {
        $copies = [int] $payload.copies
    }

    $doc.StartPrint('', 0) | Out-Null
    $doc.PrintOut($copies, 0) | Out-Null
    $doc.EndPrint() | Out-Null
    Write-Output "OK"
}
finally {
    if ($null -ne $doc) {
        try { $doc.Close() | Out-Null } catch {}
        [void][System.Runtime.InteropServices.Marshal]::ReleaseComObject($doc)
    }
}
""";
    }

    private static String loadSelectedPrinter() {
        try {
            if (Files.exists(SELECTED_PRINTER_FILE)) {
                return Files.readString(SELECTED_PRINTER_FILE, StandardCharsets.UTF_8).trim();
            }
        } catch (IOException ignored) {
        }
        return "";
    }

    private static void saveSelectedPrinter(String name) {
        try {
            ensureAppDataDir();
            Files.writeString(SELECTED_PRINTER_FILE, name, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new RuntimeException("No se pudo guardar la impresora seleccionada", e);
        }
    }

    private static List<String> listPrinterNames() {
        List<String> names = new ArrayList<>();
        PrintService[] services = PrintServiceLookup.lookupPrintServices(null, null);
        for (PrintService service : services) {
            names.add(service.getName());
        }
        return names;
    }

    private static PrintService findPrinterByName(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        PrintService[] services = PrintServiceLookup.lookupPrintServices(null, null);
        for (PrintService service : services) {
            if (service.getName().equalsIgnoreCase(name.trim())) {
                return service;
            }
        }
        return null;
    }

    private static void printEscPos(PrintService printer, byte[] bytes) throws Exception {
        DocPrintJob job = printer.createPrintJob();
        Doc doc = new SimpleDoc(bytes, DocFlavor.BYTE_ARRAY.AUTOSENSE, null);
        job.print(doc, null);
    }

    private static byte[] buildEscPosBytes(Map<String, Object> payload) throws Exception {
        return buildEscPosBytes(payload, null);
    }

    private static byte[] buildEscPosBytes(Map<String, Object> payload, List<String> warnings) throws Exception {
        if (payload.containsKey("rawBase64")) {
            String b64 = asString(payload.get("rawBase64"), "");
            if (!b64.isBlank()) {
                return Base64.getDecoder().decode(b64);
            }
        }

        PrintOptions options = parsePrintOptions(payload);
        Map<String, Object> template = selectTicketTemplate(payload, options, warnings);
        List<TicketTemplate.Op> ops = null;
        List<String> plainLines = null;
        if (template != null) {
            ops = TicketTemplate.render(template, templateData(payload), options, payload);
        } else {
            plainLines = plainLines(payload);
            if (plainLines.isEmpty()) {
                throw new IllegalArgumentException("JSON invalido para '" + options.ticketType + "'.");
            }
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (EscPos escpos = new EscPos(out)) {
            escpos.initializePrinter();
            escpos.setCharsetName(options.charset.name());
            Settings config = settingsRef.get();
            int paper = asInt(payload.get("paperWidthMm"), config.paperWidthMm);
            int dots = payload.containsKey("paperWidthMm") && paper != config.paperWidthMm ? (paper == 58 ? 384 : 576) : config.printableWidthDots;
            if (asBoolean(payload.get("printLogo"), config.printLogo) && Files.exists(APP_DATA_DIR.resolve("logo.png"))) {
                byte[] raster = logoRaster(Files.readAllBytes(APP_DATA_DIR.resolve("logo.png")), dots);
                escpos.write(raster, 0, raster.length);
            }

            if (options.drawer) {
                escpos.write(new byte[] {0x1B, 0x70, 0x00, 0x19, (byte) 0xFA}, 0, 5);
            }

            if (ops != null) {
                TicketTemplate.write(escpos, ops);
            } else {
                Style lineStyle = ticketStyle(options)
                    .setJustification(toJustification(options.align))
                    .setBold(options.bold);
                for (String line : plainLines) {
                    for (String paragraph : line.split("\\R", -1)) {
                        if (paragraph.isBlank()) escpos.writeLF(lineStyle, "");
                        else writeWrapped(escpos, lineStyle, paragraph, options.ticketWidth);
                    }
                }
            }

            if (options.feed > 0) {
                escpos.feed(Math.min(options.feed, 10));
            }
            if (options.cut) {
                escpos.cut(EscPos.CutMode.FULL);
            }
        }
        return out.toByteArray();
    }

    /** Devuelve la plantilla a usar, o null si el ticket es de texto libre (lines/text). */
    private static Map<String, Object> selectTicketTemplate(Map<String, Object> payload, PrintOptions options, List<String> warnings) {
        Object inline = payload.get("template");
        if (inline instanceof Map<?, ?>) {
            Map<String, Object> template = asMap(inline);
            TicketTemplate.validate(template);
            return template;
        }
        String name = asString(payload.get("templateName"), "").trim().toLowerCase(Locale.ROOT);
        if (!name.isBlank()) {
            Map<String, Object> template = loadTicketTemplate(name, warnings);
            if (template == null) {
                throw new IllegalArgumentException("No existe la plantilla de ticket: " + name);
            }
            return template;
        }
        if ("nota_venta".equals(options.ticketType) && !hasStructuredData(payload)) {
            return null;
        }
        return loadTicketTemplate(options.ticketType, warnings);
    }

    private static Map<String, Object> templateData(Map<String, Object> payload) {
        Map<String, Object> data = asMap(payload.get("data"));
        return data.isEmpty() ? asMap(payload) : data;
    }

    private static boolean isValidTicketTemplateName(String name) {
        return name != null && TICKET_TEMPLATE_NAME.matcher(name).matches();
    }

    private static void requireTicketTemplateName(String name) {
        if (!isValidTicketTemplateName(name)) {
            throw new IllegalArgumentException("Nombre de plantilla invalido. Usa de 1 a 40 letras minusculas, numeros, '_' o '-'.");
        }
    }

    private static Path customTicketTemplatePath(String name) {
        requireTicketTemplateName(name);
        return TICKET_TEMPLATE_DIR.resolve(name + ".json");
    }

    private static String readBuiltInTicketTemplate(String name) {
        if (!isValidTicketTemplateName(name)) {
            return null;
        }
        try (InputStream resource = Main.class.getResourceAsStream("/ticket-templates/" + name + ".json")) {
            if (resource != null) {
                return new String(resource.readAllBytes(), StandardCharsets.UTF_8);
            }
            Path local = Paths.get("ticket-templates", name + ".json");
            return Files.isRegularFile(local) ? Files.readString(local, StandardCharsets.UTF_8) : null;
        } catch (IOException e) {
            return null;
        }
    }

    private static String readCustomTicketTemplate(String name) {
        Path path = customTicketTemplatePath(name);
        try {
            return Files.isRegularFile(path) ? Files.readString(path, StandardCharsets.UTF_8) : null;
        } catch (IOException e) {
            throw new IllegalStateException("No se pudo leer la plantilla " + path + ": " + e.getMessage(), e);
        }
    }

    private static boolean ticketTemplateExists(String name) {
        return isValidTicketTemplateName(name)
            && (Files.isRegularFile(TICKET_TEMPLATE_DIR.resolve(name + ".json")) || readBuiltInTicketTemplate(name) != null);
    }

    private static Map<String, Object> parseTicketTemplate(String source) {
        Object parsed = Json.parse(source);
        if (!(parsed instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("La plantilla debe ser un objeto JSON con 'blocks'.");
        }
        Map<String, Object> template = asMap(parsed);
        TicketTemplate.validate(template);
        return template;
    }

    /**
     * Carga la plantilla personalizada del usuario o, si no existe o tiene errores, la incluida en la app.
     * Si la personalizada tiene errores se agrega un aviso a warnings y se usa la original.
     */
    private static Map<String, Object> loadTicketTemplate(String name, List<String> warnings) {
        requireTicketTemplateName(name);
        String customError = null;
        String custom = readCustomTicketTemplate(name);
        if (custom != null) {
            try {
                return parseTicketTemplate(custom);
            } catch (IllegalArgumentException e) {
                customError = "La plantilla personalizada '" + name + "' tiene errores: " + e.getMessage();
            }
        }
        String builtIn = readBuiltInTicketTemplate(name);
        if (builtIn == null) {
            if (customError != null) {
                throw new IllegalArgumentException(customError);
            }
            return null;
        }
        if (customError != null) {
            String message = customError + ". Se uso la plantilla original.";
            System.err.println(message);
            if (warnings != null) {
                warnings.add(message);
            }
        }
        return parseTicketTemplate(builtIn);
    }

    private static List<Map<String, Object>> listTicketTemplates() {
        List<String> names = new ArrayList<>(BUILT_IN_TICKET_TEMPLATES);
        if (Files.isDirectory(TICKET_TEMPLATE_DIR)) {
            try (var stream = Files.list(TICKET_TEMPLATE_DIR)) {
                stream.map(p -> p.getFileName().toString())
                    .filter(f -> f.endsWith(".json"))
                    .map(f -> f.substring(0, f.length() - 5))
                    .filter(Main::isValidTicketTemplateName)
                    .sorted()
                    .forEach(n -> { if (!names.contains(n)) names.add(n); });
            } catch (IOException ignored) {
            }
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (String name : names) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", name);
            item.put("builtIn", readBuiltInTicketTemplate(name) != null);
            item.put("custom", Files.isRegularFile(TICKET_TEMPLATE_DIR.resolve(name + ".json")));
            result.add(item);
        }
        return result;
    }

    private static void saveCustomTicketTemplate(String name, String source) throws IOException {
        Path target = customTicketTemplatePath(name);
        parseTicketTemplate(source);
        Files.createDirectories(TICKET_TEMPLATE_DIR);
        Path temp = Files.createTempFile(TICKET_TEMPLATE_DIR, name + "-", ".tmp");
        try {
            Files.writeString(temp, source, StandardCharsets.UTF_8);
            Files.move(temp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /**
     * Motor de plantillas de ticket. Una plantilla es un objeto JSON con una lista "blocks";
     * cada bloque produce renglones, avances, QR o codigos de barras. Los textos aceptan
     * marcadores {{Ruta.Del.Campo}} con alternativas (??), literales ('texto') y filtros (| money).
     */
    static final class TicketTemplate {
        private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{(.*?)\\}\\}");
        private static final Set<String> TYPES = Set.of("header", "text", "columns", "divider", "feed", "repeat", "group", "qr", "barcode");
        private static final Set<String> FILTERS = Set.of("upper", "lower", "trim", "money");
        private static final Set<String> ALIGNS = Set.of("left", "center", "right");
        private static final Map<String, BarCode.BarCodeSystem> BARCODE_SYSTEMS = Map.of(
            "CODE128", BarCode.BarCodeSystem.CODE128,
            "CODE93", BarCode.BarCodeSystem.CODE93_Default,
            "CODE39", BarCode.BarCodeSystem.CODE39_B,
            "EAN13", BarCode.BarCodeSystem.JAN13_B,
            "EAN8", BarCode.BarCodeSystem.JAN8_B,
            "UPCA", BarCode.BarCodeSystem.UPCA_B,
            "ITF", BarCode.BarCodeSystem.ITF_B,
            "CODABAR", BarCode.BarCodeSystem.CODABAR_B);
        private static final int MAX_DEPTH = 6;
        private static final int MAX_BLOCKS = 500;
        private static final int MAX_OPS = 20_000;

        interface Op {}
        record Line(String text, String align, boolean bold, int size) implements Op {}
        record Feed(int lines) implements Op {}
        record Qr(String data, String align, int moduleSize, QRCode.QRErrorCorrectionLevel level) implements Op {}
        record Bar(String data, String align, BarCode.BarCodeSystem system, int moduleWidth, int height, boolean hri) implements Op {}

        private TicketTemplate() {
        }

        // ---------- Validacion ----------

        static void validate(Map<String, Object> template) {
            Object blocks = template.get("blocks");
            if (!(blocks instanceof List<?>)) {
                throw new IllegalArgumentException("La plantilla debe tener 'blocks' como lista de bloques.");
            }
            int[] count = {0};
            validateBlocks((List<?>) blocks, "", 1, count);
        }

        private static void validateBlocks(List<?> blocks, String where, int depth, int[] count) {
            if (depth > MAX_DEPTH) {
                throw new IllegalArgumentException(where + ": demasiados niveles anidados (maximo " + MAX_DEPTH + ").");
            }
            for (int i = 0; i < blocks.size(); i++) {
                // Numeracion desde 1 para que el usuario ubique el bloque, p. ej. "Bloque 14 > bloque 2".
                String at = (where.isEmpty() ? "Bloque " : where + " > bloque ") + (i + 1);
                if (++count[0] > MAX_BLOCKS) {
                    throw new IllegalArgumentException("La plantilla tiene demasiados bloques (maximo " + MAX_BLOCKS + ").");
                }
                if (!(blocks.get(i) instanceof Map<?, ?> raw)) {
                    throw new IllegalArgumentException(at + ": cada bloque debe ser un objeto { \"type\": ... }.");
                }
                Map<String, Object> block = asMap(raw);
                String type = asString(block.get("type"), "");
                if (!TYPES.contains(type)) {
                    throw new IllegalArgumentException(at + ": tipo '" + type + "' desconocido. Usa: " + String.join(", ", TYPES.stream().sorted().toList()) + ".");
                }
                at = at + " (" + type + ")";
                for (String key : List.of("value", "left", "right", "if", "unless", "source", "char")) {
                    Object value = block.get(key);
                    if (value != null && !(value instanceof String)) {
                        throw new IllegalArgumentException(at + ": '" + key + "' debe ser texto.");
                    }
                    if (value != null) {
                        boolean bare = key.equals("if") || key.equals("unless") || key.equals("source");
                        validateText((String) value, at + "." + key, bare);
                    }
                }
                if (block.containsKey("align") && !ALIGNS.contains(asString(block.get("align"), ""))) {
                    throw new IllegalArgumentException(at + ": 'align' debe ser left, center o right.");
                }
                if (block.containsKey("bold") && !(block.get("bold") instanceof Boolean)) {
                    throw new IllegalArgumentException(at + ": 'bold' debe ser true o false.");
                }
                checkRange(block, "size", 1, 3, at);
                checkRange(block, "maxLines", 1, 50, at);
                checkRange(block, "lines", 0, 10, at);
                checkRange(block, "spacing", 0, 3, at);
                checkRange(block, "qrSize", 2, 10, at);
                checkRange(block, "height", 1, 255, at);
                checkRange(block, "barWidth", 2, 6, at);
                switch (type) {
                    case "text", "qr", "barcode" -> require(block, "value", at);
                    case "columns" -> {
                        if (block.get("left") == null && block.get("right") == null) {
                            throw new IllegalArgumentException(at + ": requiere 'left' y/o 'right'.");
                        }
                    }
                    case "repeat" -> require(block, "source", at);
                    default -> {
                    }
                }
                if (type.equals("repeat") || type.equals("group")) {
                    if (!(block.get("blocks") instanceof List<?> children)) {
                        throw new IllegalArgumentException(at + ": requiere 'blocks' con los bloques internos.");
                    }
                    validateBlocks(children, at, depth + 1, count);
                }
                if (block.containsKey("qrErrorLevel") && !Set.of("L", "M", "Q", "H").contains(asString(block.get("qrErrorLevel"), "").toUpperCase(Locale.ROOT))) {
                    throw new IllegalArgumentException(at + ": 'qrErrorLevel' debe ser L, M, Q o H.");
                }
                if (block.containsKey("system") && !BARCODE_SYSTEMS.containsKey(asString(block.get("system"), "").toUpperCase(Locale.ROOT))) {
                    throw new IllegalArgumentException(at + ": 'system' debe ser uno de " + String.join(", ", BARCODE_SYSTEMS.keySet().stream().sorted().toList()) + ".");
                }
            }
        }

        private static void require(Map<String, Object> block, String key, String at) {
            if (asString(block.get(key), "").isEmpty()) {
                throw new IllegalArgumentException(at + ": falta '" + key + "'.");
            }
        }

        private static void checkRange(Map<String, Object> block, String key, int min, int max, String at) {
            if (!block.containsKey(key)) {
                return;
            }
            Object value = block.get(key);
            if (!(value instanceof Number number) || number.doubleValue() != Math.rint(number.doubleValue())
                || number.intValue() < min || number.intValue() > max) {
                throw new IllegalArgumentException(at + ": '" + key + "' debe ser un entero entre " + min + " y " + max + ".");
            }
        }

        private static void validateText(String text, String at, boolean bareExpression) {
            if (bareExpression) {
                validateExpression(stripBraces(text), at);
                return;
            }
            Matcher m = PLACEHOLDER.matcher(text);
            int last = 0;
            while (m.find()) {
                if (text.substring(last, m.start()).contains("{{")) {
                    throw new IllegalArgumentException(at + ": marcador '{{' sin cerrar.");
                }
                validateExpression(m.group(1), at);
                last = m.end();
            }
            if (text.substring(last).contains("{{")) {
                throw new IllegalArgumentException(at + ": marcador '{{' sin cerrar.");
            }
        }

        private static void validateExpression(String expression, String at) {
            String[] parts = expression.split("\\|");
            for (String alternative : parts[0].split("\\?\\?")) {
                if (alternative.isBlank()) {
                    throw new IllegalArgumentException(at + ": expresion vacia en '" + expression + "'.");
                }
            }
            for (int i = 1; i < parts.length; i++) {
                String filter = parts[i].trim();
                if (!FILTERS.contains(filter)) {
                    throw new IllegalArgumentException(at + ": filtro '" + filter + "' desconocido. Usa: " + String.join(", ", FILTERS.stream().sorted().toList()) + ".");
                }
            }
        }

        // ---------- Render ----------

        static List<Op> render(Map<String, Object> template, Map<String, Object> data, PrintOptions options, Map<String, Object> payload) {
            validate(template);
            List<Op> ops = new ArrayList<>();
            List<Map<String, Object>> scopes = new ArrayList<>();
            scopes.add(data);
            renderBlocks((List<?>) template.get("blocks"), scopes, options, payload, ops);
            return ops;
        }

        private static void renderBlocks(List<?> blocks, List<Map<String, Object>> scopes, PrintOptions options,
                                         Map<String, Object> payload, List<Op> ops) {
            for (Object raw : blocks) {
                renderBlock(asMap(raw), scopes, options, payload, ops);
                if (ops.size() > MAX_OPS) {
                    throw new IllegalArgumentException("El ticket genera demasiados renglones (maximo " + MAX_OPS + ").");
                }
            }
        }

        private static void renderBlock(Map<String, Object> block, List<Map<String, Object>> scopes, PrintOptions options,
                                        Map<String, Object> payload, List<Op> ops) {
            if (block.containsKey("if") && !isPresent(evaluate(stripBraces(asString(block.get("if"), "")), scopes))) {
                return;
            }
            if (block.containsKey("unless") && isPresent(evaluate(stripBraces(asString(block.get("unless"), "")), scopes))) {
                return;
            }
            String type = asString(block.get("type"), "");
            int size = asInt(block.get("size"), options.fontSize);
            int width = widthFor(size, options);
            String align = asString(block.get("align"), "left");
            boolean bold = asBoolean(block.get("bold"), false);
            switch (type) {
                case "header" -> {
                    String text = interpolate(asString(block.get("value"), "{{Empresa}}"), scopes);
                    if (text.isBlank()) {
                        return;
                    }
                    int headerSize = asInt(block.get("size"), ticketFontSize(payload));
                    int spacing = asInt(block.get("spacing"), asInt(payload.get("companySpacing"), settingsRef.get().companySpacing));
                    if (spacing < 0 || spacing > 3) {
                        throw new IllegalArgumentException("Tamano de empresa: 1 a 3; espacio: 0 a 3 lineas.");
                    }
                    addLines(ops, wrap(text, widthFor(headerSize, options), 0),
                        asString(block.get("align"), "center"), asBoolean(block.get("bold"), true), headerSize);
                    if (spacing > 0) {
                        ops.add(new Feed(spacing));
                    }
                }
                case "text" -> addLines(ops, wrap(interpolate(asString(block.get("value"), ""), scopes), width,
                    asInt(block.get("maxLines"), 0)), align, bold, size);
                case "columns" -> {
                    String left = interpolate(asString(block.get("left"), ""), scopes);
                    String right = interpolate(asString(block.get("right"), ""), scopes);
                    addLines(ops, wrap(twoCol(left, right, width), width, 0), align, bold, size);
                }
                case "divider" -> {
                    String ch = asString(block.get("char"), "");
                    String line = ch.isEmpty() ? getDivider(options, width) : repeat(ch, width).substring(0, width);
                    addLines(ops, wrap(line, width, 0), align, bold, size);
                }
                case "feed" -> {
                    int lines = asInt(block.get("lines"), 1);
                    if (lines > 0) {
                        ops.add(new Feed(lines));
                    }
                }
                case "group" -> renderBlocks((List<?>) block.get("blocks"), scopes, options, payload, ops);
                case "repeat" -> {
                    Object source = evaluate(stripBraces(asString(block.get("source"), "")), scopes);
                    if (!(source instanceof List<?> items)) {
                        return;
                    }
                    for (int i = 0; i < items.size(); i++) {
                        Object item = items.get(i);
                        Map<String, Object> scope = item instanceof Map<?, ?> ? asMap(item) : new LinkedHashMap<>();
                        if (!(item instanceof Map<?, ?>)) {
                            scope.put("_item", item);
                        }
                        scope.put("_index", (long) (i + 1));
                        scope.put("_count", (long) items.size());
                        scopes.add(scope);
                        try {
                            renderBlocks((List<?>) block.get("blocks"), scopes, options, payload, ops);
                        } finally {
                            scopes.remove(scopes.size() - 1);
                        }
                    }
                }
                case "qr" -> {
                    String data = interpolate(asString(block.get("value"), ""), scopes).trim();
                    if (data.isEmpty()) {
                        return;
                    }
                    QRCode.QRErrorCorrectionLevel level = block.containsKey("qrErrorLevel")
                        ? parseQrErrorLevel(asString(block.get("qrErrorLevel"), "M")) : options.qrErrorLevel;
                    ops.add(new Qr(data, asString(block.get("align"), "center"), asInt(block.get("qrSize"), options.qrModuleSize), level));
                }
                case "barcode" -> {
                    String data = interpolate(asString(block.get("value"), ""), scopes).trim();
                    if (data.isEmpty()) {
                        return;
                    }
                    BarCode.BarCodeSystem system = BARCODE_SYSTEMS.get(asString(block.get("system"), "CODE128").toUpperCase(Locale.ROOT));
                    if (system == BarCode.BarCodeSystem.CODE128 && !data.startsWith("{")) {
                        data = "{B" + data;
                    }
                    ops.add(new Bar(data, asString(block.get("align"), "center"), system,
                        asInt(block.get("barWidth"), 2), asInt(block.get("height"), 80), asBoolean(block.get("showText"), true)));
                }
                default -> throw new IllegalArgumentException("Tipo de bloque desconocido: " + type);
            }
        }

        private static int widthFor(int size, PrintOptions options) {
            return size == 3 ? Math.max(12, options.baseWidth / 2) : options.baseWidth;
        }

        private static List<String> wrap(String text, int width, int maxLines) {
            List<String> lines = new ArrayList<>();
            appendLimited(lines, text, width, maxLines);
            return lines;
        }

        private static void addLines(List<Op> ops, List<String> lines, String align, boolean bold, int size) {
            for (String line : lines) {
                ops.add(new Line(line, align, bold, size));
            }
        }

        // ---------- Expresiones ----------

        /** Permite escribir "if": "{{Venta.Qr}}" ademas de "if": "Venta.Qr". */
        private static String stripBraces(String expression) {
            String e = expression.trim();
            return e.startsWith("{{") && e.endsWith("}}") ? e.substring(2, e.length() - 2) : e;
        }

        static String interpolate(String text, List<Map<String, Object>> scopes) {
            Matcher m = PLACEHOLDER.matcher(text);
            StringBuilder sb = new StringBuilder();
            while (m.find()) {
                m.appendReplacement(sb, Matcher.quoteReplacement(evaluateText(m.group(1), scopes)));
            }
            m.appendTail(sb);
            return sb.toString();
        }

        private static String evaluateText(String expression, List<Map<String, Object>> scopes) {
            String[] parts = expression.split("\\|");
            String value = toText(evaluate(parts[0], scopes));
            for (int i = 1; i < parts.length; i++) {
                value = applyFilter(parts[i].trim(), value);
            }
            return value;
        }

        /** Evalua "A ?? B ?? 'literal'": devuelve la primera alternativa con valor. */
        static Object evaluate(String expression, List<Map<String, Object>> scopes) {
            String alternatives = expression.split("\\|")[0];
            for (String raw : alternatives.split("\\?\\?")) {
                String alternative = raw.trim();
                if (alternative.length() >= 2 && (alternative.startsWith("'") && alternative.endsWith("'")
                    || alternative.startsWith("\"") && alternative.endsWith("\""))) {
                    return alternative.substring(1, alternative.length() - 1);
                }
                Object value = resolvePath(alternative, scopes);
                if (isPresent(value)) {
                    return value;
                }
            }
            return null;
        }

        private static Object resolvePath(String path, List<Map<String, Object>> scopes) {
            String[] segments = path.split("\\.");
            for (int s = scopes.size() - 1; s >= 0; s--) {
                Map<String, Object> scope = scopes.get(s);
                if (!scope.containsKey(segments[0])) {
                    continue;
                }
                Object current = scope.get(segments[0]);
                for (int i = 1; i < segments.length && current != null; i++) {
                    if (current instanceof Map<?, ?> map) {
                        current = map.get(segments[i]);
                    } else if (current instanceof List<?> list && segments[i].matches("\\d+")) {
                        int index = Integer.parseInt(segments[i]);
                        current = index < list.size() ? list.get(index) : null;
                    } else {
                        current = null;
                    }
                }
                return current;
            }
            return null;
        }

        static boolean isPresent(Object value) {
            if (value == null || Boolean.FALSE.equals(value)) {
                return false;
            }
            if (value instanceof String s) {
                return !s.isBlank();
            }
            if (value instanceof List<?> list) {
                return !list.isEmpty();
            }
            if (value instanceof Map<?, ?> map) {
                return !map.isEmpty();
            }
            return true;
        }

        private static String toText(Object value) {
            if (value == null) {
                return "";
            }
            if (value instanceof Map<?, ?> || value instanceof List<?>) {
                return Json.stringify(value);
            }
            return String.valueOf(value);
        }

        private static String applyFilter(String filter, String value) {
            return switch (filter) {
                case "upper" -> value.toUpperCase(Locale.ROOT);
                case "lower" -> value.toLowerCase(Locale.ROOT);
                case "trim" -> value.trim();
                case "money" -> formatMoney(value);
                default -> value;
            };
        }

        private static String formatMoney(String value) {
            String clean = value.replace("$", "").replace(",", "").trim();
            if (clean.isEmpty()) {
                return value;
            }
            try {
                BigDecimal number = new BigDecimal(clean).setScale(2, RoundingMode.HALF_UP);
                return new DecimalFormat("#,##0.00", DecimalFormatSymbols.getInstance(Locale.US)).format(number);
            } catch (NumberFormatException e) {
                return value;
            }
        }

        // ---------- Salida ----------

        static void write(EscPos escpos, List<Op> ops) throws Exception {
            for (Op op : ops) {
                if (op instanceof Line line) {
                    escpos.writeLF(styleFor(line.size()).setJustification(toJustification(line.align())).setBold(line.bold()), line.text());
                } else if (op instanceof Feed feed) {
                    escpos.feed(feed.lines());
                } else if (op instanceof Qr qr) {
                    QRCode qrCode = new QRCode()
                        .setJustification(toJustification(qr.align()))
                        .setSize(qr.moduleSize())
                        .setErrorCorrectionLevel(qr.level());
                    escpos.write(qrCode, qr.data());
                    escpos.writeLF("");
                } else if (op instanceof Bar bar) {
                    BarCode barCode = new BarCode()
                        .setSystem(bar.system())
                        .setJustification(toJustification(bar.align()))
                        .setBarCodeSize(bar.moduleWidth(), bar.height())
                        .setHRIPosition(bar.hri() ? BarCode.BarCodeHRIPosition.BelowBarCode : BarCode.BarCodeHRIPosition.NotPrinted_Default);
                    escpos.write(barCode, bar.data());
                }
            }
        }

        /** Representacion para la vista previa de la UI web. */
        static List<Map<String, Object>> preview(List<Op> ops) {
            List<Map<String, Object>> lines = new ArrayList<>();
            for (Op op : ops) {
                Map<String, Object> item = new LinkedHashMap<>();
                if (op instanceof Line line) {
                    item.put("type", "text");
                    item.put("text", line.text());
                    item.put("align", line.align());
                    item.put("bold", line.bold());
                    item.put("size", line.size());
                } else if (op instanceof Feed feed) {
                    item.put("type", "feed");
                    item.put("lines", feed.lines());
                } else if (op instanceof Qr qr) {
                    item.put("type", "qr");
                    item.put("value", qr.data());
                    item.put("align", qr.align());
                } else if (op instanceof Bar bar) {
                    item.put("type", "barcode");
                    item.put("value", bar.data().startsWith("{") ? bar.data().substring(2) : bar.data());
                    item.put("align", bar.align());
                }
                lines.add(item);
            }
            return lines;
        }
    }

    private static int ticketFontSize(Map<String, Object> payload) {
        int size = asInt(payload.get("ticketFontSize"), asInt(payload.get("companyFontSize"), settingsRef.get().companyFontSize));
        if (size < 1 || size > 3) throw new IllegalArgumentException("Tamano de letra del ticket: 1 a 3.");
        return size;
    }

    private static Style ticketStyle(PrintOptions options) {
        return styleFor(options.fontSize);
    }

    /** 1 = normal, 2 = doble altura, 3 = doble ancho y altura. */
    private static Style styleFor(int size) {
        return new Style().setFontName(Style.FontName.Font_A_Default)
            .setFontSize(size == 3 ? Style.FontSize._2 : Style.FontSize._1,
                size >= 2 ? Style.FontSize._2 : Style.FontSize._1);
    }

    private static void writeWrapped(EscPos escpos, Style style, String text, int width) throws Exception {
        List<String> tmp = new ArrayList<>();
        appendWrapped(tmp, text, width);
        for (String line : tmp) {
            escpos.writeLF(style, line);
        }
    }

    private static String detectTicketType(Map<String, Object> payload) {
        String type = asString(payload.get("ticketType"), "");
        if (type.isBlank()) {
            type = asString(payload.get("tipo"), "");
        }
        if (type.isBlank()) {
            type = asString(payload.get("type"), "");
        }
        if (type.isBlank()) {
            return "nota_venta";
        }
        type = type.trim().toLowerCase(Locale.ROOT);
        if ("factura".equals(type) || "nota_venta".equals(type) || ticketTemplateExists(type)) {
            return type;
        }
        return "nota_venta";
    }

    private static PrintOptions parsePrintOptions(Map<String, Object> payload) {
        PrintOptions options = new PrintOptions();
        options.ticketType = detectTicketType(payload);
        options.align = asString(payload.get("align"), "left").toLowerCase(Locale.ROOT);
        options.bold = asBoolean(payload.get("bold"), false);
        options.cut = asBoolean(payload.get("cut"), true);
        options.drawer = asBoolean(payload.get("drawer"), false);
        options.feed = asInt(payload.get("feed"), 3);
        options.ticketWidth = parseTicketWidth(payload);
        options.baseWidth = options.ticketWidth;
        options.fontSize = ticketFontSize(payload);
        if (options.fontSize == 3) options.ticketWidth = Math.max(12, options.ticketWidth / 2);
        options.designVersion = parseDesignVersion(payload);
        options.qrModuleSize = clamp(asInt(payload.get("qrSize"), 4), 2, 10);
        options.qrErrorLevel = parseQrErrorLevel(asString(payload.get("qrErrorLevel"), "L"));

        String charsetName = asString(payload.get("charset"), "Cp850");
        try {
            options.charset = Charset.forName(charsetName);
        } catch (Exception e) {
            options.charset = Charset.forName("Cp850");
        }
        return options;
    }

    private static List<String> plainLines(Map<String, Object> payload) {
        List<String> lines = new ArrayList<>();
        Object linesObj = payload.get("lines");
        if (linesObj instanceof List<?>) {
            for (Object item : (List<?>) linesObj) {
                lines.add(item == null ? "" : String.valueOf(item));
            }
        } else {
            String single = asString(payload.get("text"), "");
            if (!single.isBlank()) {
                lines.add(single);
            }
        }
        return lines;
    }

    private static int parseTicketWidth(Map<String, Object> payload) {
        Settings settings = settingsRef.get();
        int paper = asInt(payload.get("paperWidthMm"), settings.paperWidthMm);
        if (paper != 58 && paper != 80) throw new IllegalArgumentException("paperWidthMm debe ser 58 u 80.");
        int fallback = payload.containsKey("paperWidthMm") && paper != settings.paperWidthMm ? (paper == 58 ? 32 : 42) : settings.charactersPerLine;
        int width = asInt(payload.get("charactersPerLine"), asInt(payload.get("ticketWidth"), fallback));
        if (width == 32 || width == 42 || width == 48) {
            return width;
        }
        if (width < 24 || width > 72) throw new IllegalArgumentException("charactersPerLine debe estar entre 24 y 72.");
        return width;
    }

    private static String parseDesignVersion(Map<String, Object> payload) {
        String value = asString(payload.get("designVersion"), "v1").trim();
        return value.isBlank() ? "v1" : value.toLowerCase(Locale.ROOT);
    }

    private static QRCode.QRErrorCorrectionLevel parseQrErrorLevel(String level) {
        String v = level == null ? "M" : level.trim().toUpperCase(Locale.ROOT);
        return switch (v) {
            case "L" -> QRCode.QRErrorCorrectionLevel.QR_ECLEVEL_L;
            case "Q" -> QRCode.QRErrorCorrectionLevel.QR_ECLEVEL_Q;
            case "H" -> QRCode.QRErrorCorrectionLevel.QR_ECLEVEL_H;
            default -> QRCode.QRErrorCorrectionLevel.QR_ECLEVEL_M_Default;
        };
    }

    private static int clamp(int value, int min, int max) {
        if (value < min) {
            return min;
        }
        if (value > max) {
            return max;
        }
        return value;
    }

    private static EscPosConst.Justification toJustification(String align) {
        if ("center".equalsIgnoreCase(align)) {
            return EscPosConst.Justification.Center;
        }
        if ("right".equalsIgnoreCase(align)) {
            return EscPosConst.Justification.Right;
        }
        return EscPosConst.Justification.Left_Default;
    }

    private static boolean hasStructuredData(Map<String, Object> payload) {
        Map<String, Object> data = asMap(payload.get("data"));
        return !data.isEmpty() && data.containsKey("Venta");
    }

    private static String getDivider(PrintOptions options, int width) {
        if ("v2".equals(options.designVersion) || "compact".equals(options.designVersion)) {
            return repeat("=", width);
        }
        return repeat("-", width);
    }

    static class PrintOptions {
        int fontSize;
        /** Caracteres por linea con letra normal; ticketWidth es el ancho efectivo con el tamano global. */
        int baseWidth;
        String ticketType;
        String align;
        boolean bold;
        boolean cut;
        boolean drawer;
        int feed;
        Charset charset;
        int ticketWidth;
        String designVersion;
        int qrModuleSize;
        QRCode.QRErrorCorrectionLevel qrErrorLevel;
    }

    private static Map<String, Object> asMap(Object value) {
        if (value instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                out.put(String.valueOf(e.getKey()), e.getValue());
            }
            return out;
        }
        return new LinkedHashMap<>();
    }

    private static void appendProductText(List<String> lines, String text, int width) {
        appendLimited(lines, text, width, 2);
    }

    /** Ajusta el texto al ancho; si maxLines > 0 y no cabe, corta en esa linea y agrega "...". */
    private static void appendLimited(List<String> lines, String text, int width, int maxLines) {
        List<String> wrapped = new ArrayList<>();
        appendWrapped(wrapped, text, width);
        if (maxLines > 0 && wrapped.size() > maxLines) {
            String last = wrapped.get(maxLines - 1);
            wrapped.set(maxLines - 1, last.substring(0, Math.min(last.length(), width - 3)).stripTrailing() + "...");
            wrapped = wrapped.subList(0, maxLines);
        }
        lines.addAll(wrapped);
    }

    private static void appendWrapped(List<String> lines, String text, int width) {
        if (text == null || text.isBlank()) {
            return;
        }
        String normalized = text.replace("\r", " ").replace("\n", " ").trim();
        while (normalized.length() > width) {
            int cut = normalized.lastIndexOf(' ', width);
            if (cut <= 0) {
                cut = width;
            }
            lines.add(normalized.substring(0, cut).trim());
            normalized = normalized.substring(cut).trim();
        }
        if (!normalized.isBlank()) {
            lines.add(normalized);
        }
    }

    private static String repeat(String text, int count) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) {
            sb.append(text);
        }
        return sb.toString();
    }

    private static String twoCol(String left, String right, int width) {
        if (left == null) {
            left = "";
        }
        if (right == null) {
            right = "";
        }
        int spaces = width - left.length() - right.length();
        if (spaces < 1) {
            spaces = 1;
        }
        return left + repeat(" ", spaces) + right;
    }

    private static String asString(Object value, String fallback) {
        return value == null ? fallback : String.valueOf(value);
    }

    private static boolean asBoolean(Object value, boolean fallback) {
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof String) {
            return Boolean.parseBoolean((String) value);
        }
        return fallback;
    }

    private static int asInt(Object value, int fallback) {
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        if (value instanceof String) {
            try {
                return Integer.parseInt((String) value);
            } catch (NumberFormatException ignored) {
            }
        }
        return fallback;
    }


    private static void setJsonHeaders(Headers headers) {
        headers.set("Content-Type", "application/json; charset=utf-8");
        headers.set("Access-Control-Allow-Origin", "*");
        headers.set("Access-Control-Allow-Methods", "GET,POST,OPTIONS");
        headers.set("Access-Control-Allow-Headers", "Content-Type");
    }

    private static void sendJson(HttpExchange exchange, int statusCode, Map<String, Object> body) throws IOException {
        byte[] response = Json.stringify(body).getBytes(StandardCharsets.UTF_8);
        setJsonHeaders(exchange.getResponseHeaders());
        exchange.sendResponseHeaders(statusCode, response.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(response);
        }
    }

    private static void sendHtml(HttpExchange exchange, String html) throws IOException {
        byte[] response = html.getBytes(StandardCharsets.UTF_8);
        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", "text/html; charset=utf-8");
        headers.set("Access-Control-Allow-Origin", "*");
        exchange.sendResponseHeaders(200, response.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(response);
        }
    }

    private static String readBody(HttpExchange exchange) throws IOException {
        return new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    private static boolean handleOptions(HttpExchange exchange) throws IOException {
        if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
            setJsonHeaders(exchange.getResponseHeaders());
            exchange.sendResponseHeaders(204, -1);
            return true;
        }
        return false;
    }

    private static BufferedImage decodeLogo(byte[] bytes) throws IOException {
        if (bytes.length > 2 * 1024 * 1024) throw new IllegalArgumentException("Logotipo demasiado grande (maximo 2 MB).");
        try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw new IllegalArgumentException("Usa una imagen PNG o JPEG.");
            ImageReader reader = readers.next();
            try {
                String format = reader.getFormatName();
                if (!format.equalsIgnoreCase("png") && !format.equalsIgnoreCase("jpeg")) throw new IllegalArgumentException("Usa PNG o JPEG.");
                reader.setInput(input);
                int w = reader.getWidth(0), h = reader.getHeight(0);
                if (w < 1 || h < 1 || w > 4096 || h > 4096 || (long) w * h > 8_000_000) throw new IllegalArgumentException("Imagen demasiado grande; maximo 4096 px y 8 megapixeles.");
                return reader.read(0);
            } finally { reader.dispose(); }
        }
    }

    private static byte[] logoRaster(byte[] bytes, int maxWidth) throws IOException {
        BufferedImage original = decodeLogo(bytes);
        double scale = Math.min(1.0, Math.min((double) maxWidth / original.getWidth(), 512.0 / original.getHeight()));
        int width = Math.max(1, (int) (original.getWidth() * scale));
        int height = Math.max(1, (int) (original.getHeight() * scale));
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        graphics.setColor(java.awt.Color.WHITE);
        graphics.fillRect(0, 0, width, height);
        graphics.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        graphics.drawImage(original, 0, 0, width, height, null);
        graphics.dispose();
        int rowBytes = (width + 7) / 8;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[] {27, 97, 1, 29, 118, 48, 0, (byte) rowBytes, (byte) (rowBytes >> 8), (byte) height, (byte) (height >> 8)});
        for (int y = 0; y < height; y++) {
            for (int b = 0; b < rowBytes; b++) {
                int value = 0;
                for (int bit = 0; bit < 8; bit++) {
                    int x = b * 8 + bit;
                    if (x < width) {
                        int rgb = image.getRGB(x, y);
                        int luminance = (((rgb >> 16) & 255) * 299 + ((rgb >> 8) & 255) * 587 + (rgb & 255) * 114) / 1000;
                        if (luminance < 160) value |= 128 >> bit;
                    }
                }
                out.write(value);
            }
        }
        out.write(new byte[] {10, 27, 97, 0});
        return out.toByteArray();
    }

    static class TicketConfigHandler implements HttpHandler {
        public void handle(HttpExchange exchange) throws IOException {
            if (handleOptions(exchange)) return;
            try {
                if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                    Map<String, Object> payload = asMap(Json.parse(readBody(exchange)));
                    Settings current = settingsRef.get();
                    int paper = asInt(payload.get("paperWidthMm"), current.paperWidthMm);
                    if (paper != 58 && paper != 80) throw new IllegalArgumentException("Papel: 58 u 80 mm.");
                    int chars = asInt(payload.get("charactersPerLine"), paper == current.paperWidthMm ? current.charactersPerLine : paper == 58 ? 32 : 42);
                    int dots = asInt(payload.get("printableWidthDots"), paper == current.paperWidthMm ? current.printableWidthDots : paper == 58 ? 384 : 576);
                    int companySize = ticketFontSize(payload);
                    int companySpacing = asInt(payload.get("companySpacing"), current.companySpacing);
                    if (companySize < 1 || companySize > 3 || companySpacing < 0 || companySpacing > 3)
                        throw new IllegalArgumentException("Tamano de empresa: 1 a 3; espacio: 0 a 3 lineas.");
                    if (chars < 24 || chars > 72) throw new IllegalArgumentException("Caracteres por linea: 24 a 72.");
                    if (dots < 128 || dots > (paper == 58 ? 384 : 576)) throw new IllegalArgumentException("Ancho imprimible fuera del rango para este papel.");
                    synchronized (current) {
                        int oldPaper = current.paperWidthMm, oldChars = current.charactersPerLine, oldDots = current.printableWidthDots;
                        boolean oldLogo = current.printLogo;
                        int oldCompanySize = current.companyFontSize, oldCompanySpacing = current.companySpacing;
                        current.paperWidthMm = paper;
                        current.charactersPerLine = chars;
                        current.printableWidthDots = dots;
                        current.printLogo = asBoolean(payload.get("printLogo"), current.printLogo);
                        current.companyFontSize = companySize;
                        current.companySpacing = companySpacing;
                        try { saveSettings(current); }
                        catch (RuntimeException e) {
                            current.paperWidthMm = oldPaper; current.charactersPerLine = oldChars;
                            current.printableWidthDots = oldDots; current.printLogo = oldLogo;
                            current.companyFontSize = oldCompanySize; current.companySpacing = oldCompanySpacing; throw e;
                        }
                    }
                } else if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                    sendJson(exchange, 405, Map.of("ok", false, "error", "Metodo no permitido")); return;
                }
                Settings config = settingsRef.get();
                sendJson(exchange, 200, Map.of("ok", true, "paperWidthMm", config.paperWidthMm,
                    "charactersPerLine", config.charactersPerLine, "printableWidthDots", config.printableWidthDots,
                    "printLogo", config.printLogo, "hasLogo", Files.exists(APP_DATA_DIR.resolve("logo.png")),
                    "ticketFontSize", config.companyFontSize, "companyFontSize", config.companyFontSize, "companySpacing", config.companySpacing));
            } catch (IllegalArgumentException e) {
                sendJson(exchange, 400, Map.of("ok", false, "error", e.getMessage()));
            } catch (Exception e) {
                e.printStackTrace(System.err);
                sendJson(exchange, 500, Map.of("ok", false, "error", "No se pudo guardar la configuracion. Revisa los permisos de " + SETTINGS_FILE));
            }
        }
    }

    static class LogoHandler implements HttpHandler {
        public void handle(HttpExchange exchange) throws IOException {
            if (handleOptions(exchange)) return;
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, Map.of("ok", false, "error", "Metodo no permitido")); return;
            }
            try {
                byte[] bytes = exchange.getRequestBody().readNBytes(2 * 1024 * 1024 + 1);
                if (bytes.length == 0) {
                    Files.deleteIfExists(APP_DATA_DIR.resolve("logo.png"));
                } else {
                    BufferedImage image = decodeLogo(bytes);
                    double scale = Math.min(1.0, Math.min(576.0 / image.getWidth(), 512.0 / image.getHeight()));
                    if (scale < 1.0) {
                        BufferedImage resized = new BufferedImage(Math.max(1, (int) (image.getWidth() * scale)),
                            Math.max(1, (int) (image.getHeight() * scale)), BufferedImage.TYPE_INT_ARGB);
                        var graphics = resized.createGraphics();
                        graphics.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION,
                            java.awt.RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                        graphics.drawImage(image, 0, 0, resized.getWidth(), resized.getHeight(), null);
                        graphics.dispose();
                        image = resized;
                    }
                    ensureAppDataDir();
                    Path temp = Files.createTempFile(APP_DATA_DIR, "logo-", ".png");
                    try {
                        ImageIO.write(image, "png", temp.toFile());
                        Files.move(temp, APP_DATA_DIR.resolve("logo.png"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    } finally { Files.deleteIfExists(temp); }
                }
                sendJson(exchange, 200, Map.of("ok", true));
            } catch (IllegalArgumentException e) {
                sendJson(exchange, 400, Map.of("ok", false, "error", e.getMessage()));
            } catch (Exception e) {
                sendJson(exchange, 500, Map.of("ok", false, "error", "No se pudo guardar el logotipo."));
            }
        }
    }

    private static String queryParam(HttpExchange exchange, String key) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null) {
            return "";
        }
        for (String part : query.split("&")) {
            int eq = part.indexOf('=');
            String name = URLDecoder.decode(eq < 0 ? part : part.substring(0, eq), StandardCharsets.UTF_8);
            if (name.equals(key)) {
                return eq < 0 ? "" : URLDecoder.decode(part.substring(eq + 1), StandardCharsets.UTF_8);
            }
        }
        return "";
    }

    private static String readBodyLimited(HttpExchange exchange, int maxBytes) throws IOException {
        byte[] bytes = exchange.getRequestBody().readNBytes(maxBytes + 1);
        if (bytes.length > maxBytes) {
            throw new IllegalArgumentException("El contenido supera el maximo de " + (maxBytes / 1024) + " KB.");
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static Map<String, Object> ticketTemplateResponse(String name) {
        String custom = readCustomTicketTemplate(name);
        String builtIn = readBuiltInTicketTemplate(name);
        if (custom == null && builtIn == null) {
            return null;
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("ok", true);
        response.put("name", name);
        response.put("custom", custom != null);
        response.put("builtIn", builtIn != null);
        response.put("source", custom != null ? custom : builtIn);
        if (custom != null) {
            try {
                parseTicketTemplate(custom);
            } catch (IllegalArgumentException e) {
                response.put("warning", "La plantilla guardada tiene errores y se imprime con la original: " + e.getMessage());
            }
        }
        return response;
    }

    /** GET /printer/templates: plantillas de ticket disponibles. */
    static class TicketTemplateListHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (handleOptions(exchange)) return;
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, Map.of("ok", false, "error", "Metodo no permitido"));
                return;
            }
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("ok", true);
            response.put("templates", listTicketTemplates());
            sendJson(exchange, 200, response);
        }
    }

    /**
     * GET /printer/template?name=x devuelve la plantilla (personalizada u original).
     * POST /printer/template?name=x guarda el JSON recibido; un cuerpo vacio elimina la personalizada.
     */
    static class TicketTemplateHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (handleOptions(exchange)) return;
            try {
                String name = queryParam(exchange, "name").trim().toLowerCase(Locale.ROOT);
                requireTicketTemplateName(name);
                if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                    String body = readBodyLimited(exchange, MAX_TEMPLATE_BYTES).trim();
                    if (body.isEmpty()) {
                        Files.deleteIfExists(customTicketTemplatePath(name));
                    } else {
                        saveCustomTicketTemplate(name, body);
                    }
                } else if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                    sendJson(exchange, 405, Map.of("ok", false, "error", "Metodo no permitido"));
                    return;
                }
                Map<String, Object> response = ticketTemplateResponse(name);
                if (response == null) {
                    if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                        sendJson(exchange, 200, Map.of("ok", true, "name", name, "deleted", true));
                    } else {
                        sendJson(exchange, 404, Map.of("ok", false, "error", "No existe la plantilla de ticket: " + name));
                    }
                    return;
                }
                sendJson(exchange, 200, response);
            } catch (IllegalArgumentException e) {
                sendJson(exchange, 400, Map.of("ok", false, "error", e.getMessage()));
            } catch (Exception e) {
                e.printStackTrace(System.err);
                sendJson(exchange, 500, Map.of("ok", false, "error", "No se pudo guardar la plantilla en " + TICKET_TEMPLATE_DIR));
            }
        }
    }

    /**
     * POST /printer/template/preview: { "name" | "template", "data", opciones de formato }.
     * Devuelve los renglones que se imprimirian, sin enviar nada a la impresora.
     */
    static class TicketTemplatePreviewHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (handleOptions(exchange)) return;
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, Map.of("ok", false, "error", "Metodo no permitido"));
                return;
            }
            try {
                Object parsed = Json.parse(readBodyLimited(exchange, MAX_TEMPLATE_BYTES * 4));
                if (!(parsed instanceof Map<?, ?>)) {
                    throw new IllegalArgumentException("JSON invalido");
                }
                Map<String, Object> payload = asMap(parsed);
                List<String> warnings = new ArrayList<>();
                Map<String, Object> template;
                if (payload.get("template") instanceof Map<?, ?> inline) {
                    template = asMap(inline);
                    TicketTemplate.validate(template);
                } else {
                    String name = asString(payload.get("name"), asString(payload.get("templateName"), "nota_venta")).trim().toLowerCase(Locale.ROOT);
                    template = loadTicketTemplate(name, warnings);
                    if (template == null) {
                        throw new IllegalArgumentException("No existe la plantilla de ticket: " + name);
                    }
                }
                PrintOptions options = parsePrintOptions(payload);
                List<TicketTemplate.Op> ops = TicketTemplate.render(template, asMap(payload.get("data")), options, payload);
                Map<String, Object> response = new LinkedHashMap<>();
                response.put("ok", true);
                response.put("width", options.baseWidth);
                response.put("lines", TicketTemplate.preview(ops));
                if (!warnings.isEmpty()) {
                    response.put("warnings", warnings);
                }
                sendJson(exchange, 200, response);
            } catch (IllegalArgumentException e) {
                sendJson(exchange, 400, Map.of("ok", false, "error", e.getMessage()));
            } catch (Exception e) {
                sendJson(exchange, 500, Map.of("ok", false, "error", String.valueOf(e.getMessage())));
            }
        }
    }

    static class RootHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, Map.of("ok", false, "error", "Metodo no permitido"));
                return;
            }
            String html;
            try (InputStream resource = Main.class.getResourceAsStream("/web/index.html")) {
                html = resource == null ? Files.readString(Paths.get("web/index.html"), StandardCharsets.UTF_8)
                    : new String(resource.readAllBytes(), StandardCharsets.UTF_8);
            }
            sendHtml(exchange, html);
        }
    }

    static class HealthHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (handleOptions(exchange)) {
                return;
            }
            sendJson(exchange, 200, Map.of("ok", true, "service", "ticket-printer", "selected", selectedPrinter.get()));
        }
    }

    static class PrintersHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (handleOptions(exchange)) {
                return;
            }
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, Map.of("ok", false, "error", "Metodo no permitido"));
                return;
            }
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("ok", true);
            response.put("selected", selectedPrinter.get());
            response.put("printers", listPrinterNames());
            sendJson(exchange, 200, response);
        }
    }

    static class QueueHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (handleOptions(exchange)) {
                return;
            }
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, Map.of("ok", false, "error", "Metodo no permitido"));
                return;
            }
            String selected = selectedPrinter.get();
            PrintService printer = findPrinterByName(selected);
            if (printer == null) {
                sendJson(exchange, 400, Map.of("ok", false, "error", "No hay impresora seleccionada"));
                return;
            }
            PrintServiceAttributeSet attrs = printer.getAttributes();
            QueuedJobCount queued = (QueuedJobCount) attrs.get(QueuedJobCount.class);
            PrinterIsAcceptingJobs accepting = (PrinterIsAcceptingJobs) attrs.get(PrinterIsAcceptingJobs.class);
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("ok", true);
            response.put("printer", printer.getName());
            response.put("queueCount", queued == null ? null : queued.getValue());
            response.put("acceptingJobs", accepting == null ? null : accepting.toString());
            sendJson(exchange, 200, response);
        }
    }

    static class SelectPrinterHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (handleOptions(exchange)) {
                return;
            }
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, Map.of("ok", false, "error", "Metodo no permitido"));
                return;
            }
            try {
                String body = readBody(exchange);
                Object parsed = Json.parse(body);
                if (!(parsed instanceof Map<?, ?> map)) {
                    sendJson(exchange, 400, Map.of("ok", false, "error", "JSON invalido"));
                    return;
                }
                String name = asString(map.get("name"), "").trim();
                if (name.isBlank()) {
                    sendJson(exchange, 400, Map.of("ok", false, "error", "Falta 'name'"));
                    return;
                }
                PrintService printer = findPrinterByName(name);
                if (printer == null) {
                    sendJson(exchange, 404, Map.of("ok", false, "error", "Impresora no encontrada"));
                    return;
                }
                updateSelectedPrinter(printer.getName());
                sendJson(exchange, 200, Map.of("ok", true, "selected", printer.getName()));
            } catch (Exception e) {
                sendJson(exchange, 500, Map.of("ok", false, "error", e.getMessage()));
            }
        }
    }

    static class BrotherLabelConfigHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (handleOptions(exchange)) {
                return;
            }
            try {
                if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                    sendJson(exchange, 200, brotherLabelConfigResponse());
                    return;
                }
                if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                    sendJson(exchange, 405, Map.of("ok", false, "error", "Metodo no permitido"));
                    return;
                }

                String body = readBody(exchange);
                Object parsed = Json.parse(body);
                if (!(parsed instanceof Map<?, ?> map)) {
                    sendJson(exchange, 400, Map.of("ok", false, "error", "JSON invalido"));
                    return;
                }

                String printerName = asString(map.get("printerName"), "").trim();
                if (printerName.isBlank()) {
                    printerName = asString(map.get("name"), "").trim();
                }
                if (printerName.isBlank()) {
                    sendJson(exchange, 400, Map.of("ok", false, "error", "Falta 'printerName'"));
                    return;
                }
                PrintService printer = findPrinterByName(printerName);
                if (printer == null) {
                    sendJson(exchange, 404, Map.of("ok", false, "error", "Impresora de etiquetas no encontrada"));
                    return;
                }

                String templateDir = asString(map.get("templateDir"), "").trim();
                if (templateDir.isBlank()) {
                    templateDir = asString(map.get("templatesDir"), "").trim();
                }
                if (templateDir.isBlank()) {
                    templateDir = defaultLabelTemplateDir().toString();
                }
                Path dir = Paths.get(templateDir).toAbsolutePath().normalize();
                if (!Files.isDirectory(dir)) {
                    sendJson(exchange, 400, Map.of("ok", false, "error", "No existe la carpeta de plantillas: " + dir));
                    return;
                }

                Settings s = settingsRef.get();
                s.labelPrinterName = printer.getName();
                s.labelTemplateDir = dir.toString();
                saveSettings(s);
                sendJson(exchange, 200, brotherLabelConfigResponse());
            } catch (Exception e) {
                sendJson(exchange, 500, Map.of("ok", false, "error", e.getMessage()));
            }
        }

        private Map<String, Object> brotherLabelConfigResponse() {
            Settings s = settingsRef.get();
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("ok", true);
            response.put("printerName", asString(s.labelPrinterName, ""));
            response.put("templateDir", asString(s.labelTemplateDir, defaultLabelTemplateDir().toString()));
            response.put("templates", listBrotherTemplateNames());
            response.put("printers", listPrinterNames());
            return response;
        }
    }

    static class PrintTicketHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (handleOptions(exchange)) {
                return;
            }
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, Map.of("ok", false, "error", "Metodo no permitido"));
                return;
            }
            try {
                String selected = selectedPrinter.get();
                PrintService printer = findPrinterByName(selected);
                if (printer == null) {
                    sendJson(exchange, 400, Map.of("ok", false, "error", "No hay impresora seleccionada. Usa /printer/select"));
                    return;
                }

                String body = readBody(exchange);
                Object parsed = Json.parse(body);
                if (!(parsed instanceof Map<?, ?> map)) {
                    sendJson(exchange, 400, Map.of("ok", false, "error", "JSON invalido"));
                    return;
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> payload = (Map<String, Object>) map;

                PrintOptions options = parsePrintOptions(payload);
                List<String> warnings = new ArrayList<>();
                byte[] bytes = buildEscPosBytes(payload, warnings);
                printEscPos(printer, bytes);
                Map<String, Object> response = new LinkedHashMap<>();
                response.put("ok", true);
                response.put("bytes", bytes.length);
                response.put("printer", printer.getName());
                response.put("ticketType", options.ticketType);
                response.put("ticketWidth", options.ticketWidth);
                response.put("designVersion", options.designVersion);
                if (!warnings.isEmpty()) {
                    response.put("warnings", warnings);
                }
                sendJson(exchange, 200, response);
            } catch (IllegalArgumentException e) {
                sendJson(exchange, 400, Map.of("ok", false, "error", e.getMessage()));
            } catch (Exception e) {
                sendJson(exchange, 500, Map.of("ok", false, "error", e.getMessage()));
            }
        }
    }

    static class BrotherLabelHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (handleOptions(exchange)) {
                return;
            }
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, Map.of("ok", false, "error", "Metodo no permitido"));
                return;
            }
            try {
                String body = readBody(exchange);
                Object parsed = Json.parse(body);
                if (!(parsed instanceof Map<?, ?> map)) {
                    sendJson(exchange, 400, Map.of("ok", false, "error", "JSON invalido"));
                    return;
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> payload = (Map<String, Object>) map;

                Map<String, Object> result = printBrotherBpacLabel(payload);
                Map<String, Object> response = new LinkedHashMap<>();
                response.put("ok", true);
                response.putAll(result);
                sendJson(exchange, 200, response);
            } catch (IllegalArgumentException e) {
                sendJson(exchange, 400, Map.of("ok", false, "error", e.getMessage()));
            } catch (Exception e) {
                sendJson(exchange, 500, Map.of(
                    "ok", false,
                    "error", e.getMessage(),
                    "hint", "Verifica que el driver Brother QL-800 y el SDK Brother b-PAC esten instalados."
                ));
            }
        }
    }

    static class Json {
        public static Object parse(String text) {
            return new Parser(text).parseValue();
        }

        public static String stringify(Object value) {
            StringBuilder sb = new StringBuilder();
            writeJson(value, sb);
            return sb.toString();
        }

        private static void writeJson(Object value, StringBuilder sb) {
            if (value == null) {
                sb.append("null");
                return;
            }
            if (value instanceof String s) {
                sb.append('"').append(escape(s)).append('"');
                return;
            }
            if (value instanceof Number || value instanceof Boolean) {
                sb.append(value);
                return;
            }
            if (value instanceof Map<?, ?> map) {
                sb.append('{');
                boolean first = true;
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (!first) {
                        sb.append(',');
                    }
                    first = false;
                    sb.append('"').append(escape(String.valueOf(entry.getKey()))).append('"').append(':');
                    writeJson(entry.getValue(), sb);
                }
                sb.append('}');
                return;
            }
            if (value instanceof List<?> list) {
                sb.append('[');
                boolean first = true;
                for (Object item : list) {
                    if (!first) {
                        sb.append(',');
                    }
                    first = false;
                    writeJson(item, sb);
                }
                sb.append(']');
                return;
            }
            sb.append('"').append(escape(String.valueOf(value))).append('"');
        }

        private static String escape(String text) {
            return text
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\b", "\\b")
                .replace("\f", "\\f")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
        }

        static class Parser {
            private final String s;
            private int i;

            Parser(String s) {
                this.s = s == null ? "" : s;
                this.i = 0;
            }

            Object parseValue() {
                skipWs();
                if (i >= s.length()) {
                    throw new IllegalArgumentException("JSON vacio");
                }
                char c = s.charAt(i);
                if (c == '{') {
                    return parseObject();
                }
                if (c == '[') {
                    return parseArray();
                }
                if (c == '"') {
                    return parseString();
                }
                if (c == 't' || c == 'f') {
                    return parseBoolean();
                }
                if (c == 'n') {
                    return parseNull();
                }
                if (c == '-' || Character.isDigit(c)) {
                    return parseNumber();
                }
                throw new IllegalArgumentException("JSON invalido cerca de: " + preview());
            }

            private Map<String, Object> parseObject() {
                Map<String, Object> map = new LinkedHashMap<>();
                expect('{');
                skipWs();
                if (peek('}')) {
                    expect('}');
                    return map;
                }
                while (true) {
                    skipWs();
                    String key = parseString();
                    skipWs();
                    expect(':');
                    Object value = parseValue();
                    map.put(key, value);
                    skipWs();
                    if (peek('}')) {
                        expect('}');
                        break;
                    }
                    expect(',');
                }
                return map;
            }

            private List<Object> parseArray() {
                List<Object> list = new ArrayList<>();
                expect('[');
                skipWs();
                if (peek(']')) {
                    expect(']');
                    return list;
                }
                while (true) {
                    list.add(parseValue());
                    skipWs();
                    if (peek(']')) {
                        expect(']');
                        break;
                    }
                    expect(',');
                }
                return list;
            }

            private String parseString() {
                expect('"');
                StringBuilder sb = new StringBuilder();
                while (i < s.length()) {
                    char c = s.charAt(i++);
                    if (c == '"') {
                        return sb.toString();
                    }
                    if (c == '\\') {
                        if (i >= s.length()) {
                            throw new IllegalArgumentException("Escape incompleto");
                        }
                        char e = s.charAt(i++);
                        switch (e) {
                            case '"': sb.append('"'); break;
                            case '\\': sb.append('\\'); break;
                            case '/': sb.append('/'); break;
                            case 'b': sb.append('\b'); break;
                            case 'f': sb.append('\f'); break;
                            case 'n': sb.append('\n'); break;
                            case 'r': sb.append('\r'); break;
                            case 't': sb.append('\t'); break;
                            case 'u': sb.append(parseUnicode()); break;
                            default: throw new IllegalArgumentException("Escape invalido: \\" + e);
                        }
                    } else {
                        sb.append(c);
                    }
                }
                throw new IllegalArgumentException("String sin cerrar");
            }

            private char parseUnicode() {
                if (i + 4 > s.length()) {
                    throw new IllegalArgumentException("Unicode incompleto");
                }
                String hex = s.substring(i, i + 4);
                i += 4;
                return (char) Integer.parseInt(hex, 16);
            }

            private Boolean parseBoolean() {
                if (s.startsWith("true", i)) {
                    i += 4;
                    return Boolean.TRUE;
                }
                if (s.startsWith("false", i)) {
                    i += 5;
                    return Boolean.FALSE;
                }
                throw new IllegalArgumentException("Boolean invalido");
            }

            private Object parseNull() {
                if (s.startsWith("null", i)) {
                    i += 4;
                    return null;
                }
                throw new IllegalArgumentException("Token invalido");
            }

            private Number parseNumber() {
                int start = i;
                if (s.charAt(i) == '-') {
                    i++;
                }
                while (i < s.length() && Character.isDigit(s.charAt(i))) {
                    i++;
                }
                if (i < s.length() && s.charAt(i) == '.') {
                    i++;
                    while (i < s.length() && Character.isDigit(s.charAt(i))) {
                        i++;
                    }
                }
                if (i < s.length() && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
                    i++;
                    if (i < s.length() && (s.charAt(i) == '+' || s.charAt(i) == '-')) {
                        i++;
                    }
                    while (i < s.length() && Character.isDigit(s.charAt(i))) {
                        i++;
                    }
                }
                String num = s.substring(start, i);
                if (num.contains(".") || num.contains("e") || num.contains("E")) {
                    return Double.parseDouble(num);
                }
                return Long.parseLong(num);
            }

            private void skipWs() {
                while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
                    i++;
                }
            }

            private void expect(char c) {
                skipWs();
                if (i >= s.length() || s.charAt(i) != c) {
                    throw new IllegalArgumentException("Se esperaba '" + c + "' cerca de: " + preview());
                }
                i++;
            }

            private boolean peek(char c) {
                skipWs();
                return i < s.length() && s.charAt(i) == c;
            }

            private String preview() {
                int end = Math.min(s.length(), i + 20);
                return s.substring(i, end);
            }
        }
    }
}
