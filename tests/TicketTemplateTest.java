import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Plantillas de ticket: render, validacion y endpoints. Nunca envia trabajos a una impresora. */
public class TicketTemplateTest {
    static final Class<?>[] MAP = {Map.class};

    static String print(Map<String, Object> payload) throws Exception {
        Map<String, Object> p = new LinkedHashMap<>(payload);
        p.putIfAbsent("printLogo", false);
        p.putIfAbsent("cut", false);
        p.putIfAbsent("feed", 0);
        p.putIfAbsent("charactersPerLine", 32);
        return new String((byte[]) PrintingRegressionTest.call("buildEscPosBytes", MAP, p), StandardCharsets.ISO_8859_1);
    }

    static Map<String, Object> template(Object... blocks) {
        return Map.of("blocks", List.of(blocks));
    }

    static void expectError(Map<String, Object> payload, String fragment) throws Exception {
        try {
            print(payload);
            throw new AssertionError("Se esperaba error: " + fragment);
        } catch (java.lang.reflect.InvocationTargetException e) {
            PrintingRegressionTest.check(e.getCause() instanceof IllegalArgumentException, "Tipo de error: " + e.getCause());
            PrintingRegressionTest.check(e.getCause().getMessage().contains(fragment),
                "Mensaje '" + e.getCause().getMessage() + "' no contiene '" + fragment + "'");
        }
    }

    public static void main(String[] args) throws Exception {
        Map<String, Object> venta = new LinkedHashMap<>();
        venta.put("Serie", "A");
        venta.put("Folio", "77");
        venta.put("Vendedor", "Laura");
        venta.put("Total", "1234.5");
        venta.put("Método de Pago", "PUE");
        venta.put("Productos", List.of(
            Map.of("Cantidad", 2, "Nombre", "Cable", "Importe", "10.00"),
            Map.of("Clave", "SRV-1", "Nombre", "", "Importe", "5.00")));
        Map<String, Object> data = Map.of("Empresa", "MI TIENDA", "Venta", venta, "Cliente", Map.of("Nombre", "Juan"));

        // Un campo nuevo se imprime solo con la plantilla, sin tocar codigo.
        String out = print(Map.of("data", data, "template", template(
            Map.of("type", "text", "value", "Vendedor: {{Venta.Vendedor}}"),
            Map.of("type", "text", "value", "Sucursal: {{Venta.Sucursal ?? 'Centro'}}"),
            Map.of("type", "text", "value", "Pago: {{Venta.Metodo de Pago ?? Venta.Método de Pago}}"),
            Map.of("type", "columns", "left", "TOTAL", "right", "$ {{Venta.Total | money}}"),
            Map.of("type", "text", "value", "{{Cliente.Nombre | upper}}"))));
        PrintingRegressionTest.check(out.contains("Vendedor: Laura\n"), "Campo nuevo");
        PrintingRegressionTest.check(out.contains("Sucursal: Centro\n"), "Valor por defecto");
        PrintingRegressionTest.check(out.contains("Pago: PUE\n"), "Alternativa con acento");
        PrintingRegressionTest.check(out.contains("TOTAL" + " ".repeat(32 - 5 - 10) + "$ 1,234.50\n"), "Columnas y filtro money");
        PrintingRegressionTest.check(out.contains("JUAN\n"), "Filtro upper");

        // repeat, _index y alternativa entre campos del producto.
        out = print(Map.of("data", data, "template", template(Map.of("type", "repeat", "source", "Venta.Productos",
            "blocks", List.of(Map.of("type", "text", "value", "{{_index}}/{{_count}} {{Nombre ?? Clave}} {{Cantidad ?? '1'}}"))))));
        PrintingRegressionTest.check(out.contains("1/2 Cable 2\n") && out.contains("2/2 SRV-1 1\n"), "Repeat de productos");

        // if / unless y grupos.
        out = print(Map.of("data", data, "template", template(
            Map.of("type", "text", "value", "CON QR", "if", "Venta.Qr"),
            Map.of("type", "text", "value", "SIN QR", "unless", "{{Venta.Qr}}"),
            Map.of("type", "group", "if", "Venta.Vendedor", "blocks", List.of(Map.of("type", "text", "value", "GRUPO"))))));
        PrintingRegressionTest.check(!out.contains("CON QR") && out.contains("SIN QR\n") && out.contains("GRUPO\n"), "Condiciones");

        // maxLines recorta con "..." y align derecha usa ESC a 2.
        out = print(Map.of("data", data, "template", template(
            Map.of("type", "text", "value", "palabra ".repeat(20), "maxLines", 1),
            Map.of("type", "text", "value", "DERECHA", "align", "right"))));
        PrintingRegressionTest.check(out.contains("palabra palabra palabra palab...\n") && !out.contains("palabra palabra palabra palabra\n"), "maxLines");
        PrintingRegressionTest.check(out.contains("\u001ba2"), "Alineacion derecha");

        // QR y codigo de barras.
        out = print(Map.of("data", Map.of("Venta", Map.of("Folio", "A123")), "template", template(
            Map.of("type", "qr", "value", "https://ejemplo.com/{{Venta.Folio}}"),
            Map.of("type", "barcode", "value", "{{Venta.Folio}}"))));
        PrintingRegressionTest.check(out.contains("https://ejemplo.com/A123"), "QR");
        PrintingRegressionTest.check(out.contains("\u001dkI") && out.contains("{BA123"), "Codigo de barras CODE128");

        // Tamano por bloque: Grande usa la mitad de caracteres.
        out = print(Map.of("data", data, "template", template(Map.of("type", "text", "value", "1234567890123456789012345", "size", 3))));
        PrintingRegressionTest.check(out.contains("1234567890123456\n"), "Ancho para tamano grande");

        // Validacion con mensajes claros.
        expectError(Map.of("template", template(Map.of("type", "titulo"))), "tipo 'titulo' desconocido");
        expectError(Map.of("template", template(Map.of("type", "text"))), "falta 'value'");
        expectError(Map.of("template", template(Map.of("type", "text", "value", "{{Total | dinero}}"))), "filtro 'dinero'");
        expectError(Map.of("template", template(Map.of("type", "text", "value", "{{Total"))), "sin cerrar");
        expectError(Map.of("template", template(Map.of("type", "text", "value", "x", "size", 5))), "'size'");
        expectError(Map.of("template", Map.of("bloques", List.of())), "'blocks'");
        expectError(Map.of("templateName", "no_existe", "data", data), "No existe la plantilla");
        expectError(Map.of("templateName", "../settings", "data", data), "Nombre de plantilla invalido");

        // Las plantillas incluidas cargan y nota_venta sigue usando las lineas libres sin data.Venta.
        PrintingRegressionTest.check(print(Map.of("ticketType", "nota_venta", "data", data)).contains("Folio: A-77\n"), "Plantilla nota_venta");
        PrintingRegressionTest.check(print(Map.of("ticketType", "factura", "data", data)).contains("Serie/Folio: A-77\n"), "Plantilla factura");
        PrintingRegressionTest.check(print(Map.of("text", "Solo texto")).contains("Solo texto\n"), "Texto libre");

        // Pagos en la nota de venta predeterminada; sin Pagos ni Recibido no aparecen esos renglones.
        Map<String, Object> ventaPagos = new LinkedHashMap<>(venta);
        ventaPagos.put("Pagos", List.of(Map.of("Forma", "Efectivo", "Importe", "150.00"),
            Map.of("Forma", "Tarjeta de débito", "Importe", "50.00")));
        ventaPagos.put("Recibido", "220.00");
        ventaPagos.put("Cambio", "20.00");
        String pagos = print(Map.of("ticketType", "nota_venta", "data", Map.of("Venta", ventaPagos)));
        PrintingRegressionTest.check(pagos.contains("FORMA DE PAGO\n")
            && pagos.contains("Efectivo" + " ".repeat(32 - 8 - 6) + "150.00\n")
            // "é" se envia en Cp850 (0x82) y aqui se lee como ISO-8859-1.
            && pagos.contains("Tarjeta de d\u0082bito" + " ".repeat(32 - 17 - 5) + "50.00\n")
            && pagos.contains("Recibido" + " ".repeat(32 - 8 - 6) + "220.00\n")
            && pagos.contains("Cambio" + " ".repeat(32 - 6 - 5) + "20.00\n"), "Pagos en nota de venta");
        String sinPagos = print(Map.of("ticketType", "nota_venta", "data", data));
        PrintingRegressionTest.check(!sinPagos.contains("FORMA DE PAGO") && !sinPagos.contains("Recibido"), "Sin pagos no se imprimen");

        // Endpoints: guardar, usar, tipo nuevo, restaurar y vista previa.
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/printer/templates", new Main.TicketTemplateListHandler());
        server.createContext("/printer/template", new Main.TicketTemplateHandler());
        server.createContext("/printer/template/preview", new Main.TicketTemplatePreviewHandler());
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        HttpClient client = HttpClient.newHttpClient();
        try {
            String custom = "{\"blocks\":[{\"type\":\"text\",\"value\":\"PERSONALIZADA {{Venta.Folio}}\"}]}";
            var saved = client.send(HttpRequest.newBuilder(URI.create(base + "/printer/template?name=nota_venta"))
                .POST(HttpRequest.BodyPublishers.ofString(custom)).build(), HttpResponse.BodyHandlers.ofString());
            PrintingRegressionTest.check(saved.statusCode() == 200 && saved.body().contains("\"custom\":true"), "Guardar plantilla: " + saved.body());
            PrintingRegressionTest.check(print(Map.of("ticketType", "nota_venta", "data", data)).contains("PERSONALIZADA 77\n"), "Usa la personalizada");

            var invalid = client.send(HttpRequest.newBuilder(URI.create(base + "/printer/template?name=nota_venta"))
                .POST(HttpRequest.BodyPublishers.ofString("{\"blocks\":[{\"type\":\"nada\"}]}")).build(), HttpResponse.BodyHandlers.ofString());
            PrintingRegressionTest.check(invalid.statusCode() == 400 && invalid.body().contains("desconocido"), "Rechaza plantilla invalida");
            PrintingRegressionTest.check(print(Map.of("ticketType", "nota_venta", "data", data)).contains("PERSONALIZADA 77\n"), "La invalida no reemplaza la guardada");

            client.send(HttpRequest.newBuilder(URI.create(base + "/printer/template?name=cotizacion"))
                .POST(HttpRequest.BodyPublishers.ofString("{\"blocks\":[{\"type\":\"text\",\"value\":\"COTIZACION {{Venta.Folio}}\"}]}")).build(), HttpResponse.BodyHandlers.ofString());
            PrintingRegressionTest.check(print(Map.of("ticketType", "cotizacion", "data", data)).contains("COTIZACION 77\n"), "Tipo de ticket nuevo");
            var list = client.send(HttpRequest.newBuilder(URI.create(base + "/printer/templates")).build(), HttpResponse.BodyHandlers.ofString());
            PrintingRegressionTest.check(list.body().contains("\"name\":\"cotizacion\",\"builtIn\":false,\"custom\":true"), "Lista de plantillas: " + list.body());

            var preview = client.send(HttpRequest.newBuilder(URI.create(base + "/printer/template/preview"))
                .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"cotizacion\",\"data\":{\"Venta\":{\"Folio\":\"9\"}},\"charactersPerLine\":32}")).build(),
                HttpResponse.BodyHandlers.ofString());
            PrintingRegressionTest.check(preview.statusCode() == 200 && preview.body().contains("\"text\":\"COTIZACION 9\"") && preview.body().contains("\"width\":32"), "Vista previa: " + preview.body());

            // Un archivo editado a mano con errores no detiene la impresion: se usa la original con aviso.
            Path file = Path.of(System.getenv("APPDATA"), "TicketPrinter", "ticket-templates", "factura.json");
            Files.writeString(file, "{ esto no es json");
            List<String> warnings = new ArrayList<>();
            var method = Main.class.getDeclaredMethod("buildEscPosBytes", Map.class, List.class);
            method.setAccessible(true);
            String facturaOut = new String((byte[]) method.invoke(null, Map.of("ticketType", "factura", "data", data, "printLogo", false), warnings), StandardCharsets.ISO_8859_1);
            PrintingRegressionTest.check(facturaOut.contains("Serie/Folio: A-77") && warnings.size() == 1, "Respaldo a plantilla original");
            var broken = client.send(HttpRequest.newBuilder(URI.create(base + "/printer/template?name=factura")).build(), HttpResponse.BodyHandlers.ofString());
            PrintingRegressionTest.check(broken.body().contains("\"warning\""), "Aviso de plantilla con errores");

            for (String name : List.of("nota_venta", "factura", "cotizacion")) {
                var reset = client.send(HttpRequest.newBuilder(URI.create(base + "/printer/template?name=" + name))
                    .POST(HttpRequest.BodyPublishers.ofString("")).build(), HttpResponse.BodyHandlers.ofString());
                PrintingRegressionTest.check(reset.statusCode() == 200, "Restaurar " + name);
            }
            PrintingRegressionTest.check(print(Map.of("ticketType", "nota_venta", "data", data)).contains("Folio: A-77\n"), "Restaurada la original");
            var gone = client.send(HttpRequest.newBuilder(URI.create(base + "/printer/template?name=cotizacion")).build(), HttpResponse.BodyHandlers.ofString());
            PrintingRegressionTest.check(gone.statusCode() == 404, "Plantilla eliminada");
        } finally {
            server.stop(0);
        }
        System.out.println("Ticket template checks passed.");
    }
}
