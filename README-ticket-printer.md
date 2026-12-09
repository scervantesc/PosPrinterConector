# Ticket Printer (ESC/POS) local

Servicio Java para imprimir tickets ESC/POS por HTTP local.
Incluye UI web, UI nativa y System Tray en Windows.
Motor de impresion: `escpos-coffee`.

## Endpoint base
- `http://127.0.0.1:5001`

## Flujo rapido
Para generar un instalador Windows con menu Inicio, escritorio opcional y desinstalador, usa `build-setup.ps1 -Compiler "C:\ruta\Inno Setup\ISCC.exe"`. Empaqueta la ultima carpeta `portable\release-*`; puedes elegir otra con `-AppSource`. El resultado es `portable\setup-*\PrinterPOS-Setup.exe`. Incluye Java y se instala para el usuario actual sin requerir administrador. La definicion del instalador esta en `packaging\PrinterPOS.iss`.

En Windows, abre `Iniciar-TicketPrinter.cmd` con doble clic. Detecta Java, inicia el servicio y abre la configuracion web. Si el servicio ya esta activo, abre esa instancia. Los errores de arranque se guardan en `.ticket-printer.stderr.log`.

1. Compilar:
```powershell
.\build-server.ps1
```

2. Iniciar en segundo plano:
```powershell
.\run-server-background.ps1
```

2.1 Iniciar con UI de Windows/System Tray:
```powershell
java -jar .\dist\TicketPrinterServer.jar
```

3. Ver impresoras instaladas:
```powershell
Invoke-RestMethod http://127.0.0.1:5001/printers
```

4. Seleccionar impresora:
```powershell
$body = @{ name = "NOMBRE_DE_TU_IMPRESORA" } | ConvertTo-Json
Invoke-RestMethod http://127.0.0.1:5001/printer/select -Method Post -ContentType "application/json" -Body $body
```

5. Imprimir ticket (POST requerido por ti):
```powershell
$ticket = @{
  ticketType = "nota_venta"
  ticketWidth = 42
  designVersion = "v1"
  lines = @("TIENDA XYZ", "Ticket #1001", "Total: $123.45", "Gracias")
  align = "left"
  bold = $false
  feed = 3
  cut = $true
  drawer = $false
  charset = "Cp850"
} | ConvertTo-Json

Invoke-RestMethod http://127.0.0.1:5001/printer -Method Post -ContentType "application/json" -Body $ticket
```

6. Detener servicio:
```powershell
.\stop-server.ps1
```

## API
- `GET /health`
- `GET /printers` -> lista de impresoras + seleccionada
- `GET /queue` -> cola de impresion de la impresora seleccionada
- `POST /printer/select` body: `{ "name": "Mi Impresora" }`
- `POST /printer` body JSON del ticket
- `GET /label/brother/config` -> configuracion de etiquetas Brother
- `POST /label/brother/config` -> guarda impresora y carpeta de plantillas Brother
- `POST /label/brother` body JSON para etiquetas Brother por SDK b-PAC

## JSON soportado en /printer
- `ticketType`: `nota_venta` o `factura`
- `ticketWidth`: recomendado `32`, `42` o `48` (tambien acepta otros valores)
- `designVersion`: `v1` o `v2`/`compact`
- `lines`: arreglo de renglones
- `text`: texto unico (alternativa a lines)
- `align`: `left|center|right`
- `bold`: `true|false`
- `feed`: lineas extra al final
- `cut`: cortar ticket
- `drawer`: abrir cajon
- `charset`: por defecto `Cp850`
- `qrSize`: tamano del QR (3 a 10, default 6)
- `qrErrorLevel`: `L|M|Q|H` (default `M`)
- `rawBase64`: bytes ESC/POS directos en base64 (si viene, se imprime tal cual)
- `data`: objeto de factura (cuando `ticketType = factura`)

- `template`: plantilla completa para este ticket (opcional, ver abajo)
- `templateName`: usa una plantilla guardada distinta a la de `ticketType`

### Nota de venta y factura estructuradas
Para `ticketType = nota_venta` (con `data.Venta`) y `ticketType = factura`, el ticket se arma con una **plantilla** a partir de `data`:
- `data.Cliente`
- `data.Venta`
- `data.Venta.Productos`

Sin `data.Venta`, `nota_venta` imprime `lines` o `text` como texto libre.

## Plantillas de ticket (diseño sin modificar codigo)
El diseño de cada tipo de ticket es un JSON con una lista de bloques. Se edita desde la UI web (seccion **Diseño del ticket**, con vista previa) o por API. Para imprimir un campo nuevo basta con que tu sistema lo envie en `data` y agregar un bloque a la plantilla.

- Plantillas incluidas: `ticket-templates\nota_venta.json` y `ticket-templates\factura.json` (dentro del JAR).
- Las personalizadas se guardan en `%APPDATA%\TicketPrinter\ticket-templates\<nombre>.json` y tienen prioridad. "Restaurar original" borra la personalizada.
- Puedes crear tipos nuevos (por ejemplo `cotizacion`) y usarlos con `"ticketType": "cotizacion"`.
- Si un archivo personalizado se edita a mano y queda con errores, se imprime con la original y la respuesta de `/printer` incluye `warnings`.

Ejemplo:
```json
{
  "blocks": [
    { "type": "header", "value": "{{Empresa}}" },
    { "type": "text", "value": "Folio: {{Venta.Serie}}-{{Venta.Folio}}" },
    { "type": "text", "value": "Vendedor: {{Venta.Vendedor}}", "if": "Venta.Vendedor" },
    { "type": "divider" },
    { "type": "repeat", "source": "Venta.Productos", "blocks": [
      { "type": "text", "value": "{{Cantidad ?? '1'}} x {{Nombre ?? Clave}}", "maxLines": 2 },
      { "type": "columns", "left": "${{Precio}}", "right": "${{Importe | money}}" }
    ]},
    { "type": "columns", "left": "TOTAL", "right": "$ {{Venta.Total | money}}", "bold": true },
    { "type": "qr", "value": "{{Venta.Qr}}", "if": "Venta.Qr" },
    { "type": "feed", "lines": 2 }
  ]
}
```

Marcadores dentro de los textos:
- `{{Venta.Folio}}`: valor del campo (vacio si no llega). Las claves pueden tener espacios o acentos: `{{Venta.Folio Fiscal}}`.
- `{{A ?? B ?? 'texto'}}`: primera alternativa con valor.
- Filtros: `| money` (1,234.50), `| upper`, `| lower`, `| trim`.
- Dentro de `repeat`: campos del elemento, `{{_index}}` (desde 1) y `{{_count}}`.

Bloques:
| type | Campos | Uso |
|---|---|---|
| `header` | `value` (por defecto `{{Empresa}}`), `spacing` | Empresa centrada en negritas con el tamano y espacio del formato guardado |
| `text` | `value`, `maxLines` | Renglon que se ajusta al ancho; con `maxLines` se corta con "..." |
| `columns` | `left`, `right` | Dos columnas en un renglon (totales) |
| `divider` | `char` | Linea separadora (por defecto `-`, o `=` con `designVersion` v2) |
| `feed` | `lines` (0 a 10) | Renglones en blanco |
| `repeat` | `source`, `blocks` | Repite los bloques por cada elemento de una lista |
| `group` | `blocks` | Agrupa bloques, normalmente con `if` |
| `qr` | `value`, `qrSize` (2 a 10), `qrErrorLevel` | Codigo QR nativo ESC/POS |
| `barcode` | `value`, `system` (CODE128, CODE39, EAN13, EAN8, UPCA, ITF, CODABAR, CODE93), `height`, `barWidth`, `showText` | Codigo de barras |

Opciones comunes: `align` (`left`, `center`, `right`), `bold`, `size` (1 normal, 2 alto, 3 grande; el grande usa la mitad de caracteres), `if` / `unless` (el bloque se imprime solo si el campo tiene valor / no lo tiene).

API:
- `GET /printer/templates`: lista de plantillas (`builtIn`, `custom`).
- `GET /printer/template?name=nota_venta`: JSON de la plantilla en uso (`source`).
- `POST /printer/template?name=nota_venta` con el JSON: valida y guarda. Cuerpo vacio: restaura la original o elimina una propia.
- `POST /printer/template/preview` con `{ "name" o "template", "data" }`: renglones que se imprimirian, sin usar la impresora.

## Pruebas
```powershell
.\run-tests.ps1
```
Compila y ejecuta `tests\*.java` con un `APPDATA` aislado en `.verification\`; no envia nada a impresoras.

## UI local para seleccionar impresora
- La UI web permite guardar papel **58 u 80 mm**, **caracteres por linea** (24 a 72) y ancho imprimible del logotipo.
- El tamano de letra de todo el ticket permite elegir **Normal**, **Alto** (doble altura) o **Grande** (doble ancho y altura), mas 0 a 3 lineas de espacio debajo. El modo Grande reduce los caracteres por linea de todo el ticket a la mitad para evitar desbordamiento. Valores iniciales: Normal y 1 linea de espacio. La API acepta `ticketFontSize` (1, 2, 3; `companyFontSize` sigue aceptandose como alias) y `companySpacing` (0 a 3) en `/printer/config` y como excepcion por ticket en `/printer`. El tamano se aplica tambien a `lines` y `text`. El espacio debajo de Empresa se aplica a notas de venta y facturas estructuradas. `rawBase64` conserva los bytes originales.
- Valores iniciales: 58 mm = 32 caracteres / 384 puntos; 80 mm = 42 caracteres / 576 puntos. Ajusta estos valores a la fuente y al area imprimible real de tu equipo.
- Carga un logotipo PNG/JPEG de hasta 2 MB desde la UI. Se convierte a blanco y negro, conserva proporciones y se reduce al ancho configurado. Los fondos transparentes se imprimen blancos.
- Guarda el formato y usa **Imprimir prueba** para calibrar. Puedes desactivar o quitar el logotipo.
- Configuracion y logotipo se guardan en `%APPDATA%\TicketPrinter`; se aplican al reiniciar.
- `GET /printer/config` consulta el formato; `POST /printer/config` guarda `{ "paperWidthMm": 58, "charactersPerLine": 32, "printableWidthDots": 384, "printLogo": true }`.
- `POST /printer/logo` recibe los bytes PNG/JPEG directamente. Un cuerpo vacio elimina el logotipo.
- En `POST /printer` puedes sobrescribir `paperWidthMm`, `charactersPerLine` y `printLogo` para un ticket. `charactersPerLine` tiene prioridad sobre el antiguo `ticketWidth`; si el cliente envia `ticketWidth`, ese ancho prevalece sobre la configuracion guardada. Omite ambos para usar el formato guardado.
- `rawBase64` permanece sin modificaciones: el cliente controla ancho, imagen y corte en ese modo.
- El logotipo usa raster ESC/POS `GS v 0`; requiere una impresora compatible. Los ajustes de caracteres controlan el formato del texto, no cambian la fuente fisica del equipo.
- Abre `http://127.0.0.1:5001/` en navegador para elegir y guardar impresora.
- En Windows tambien puedes usar la ventana nativa del programa para seleccionar impresora, abrir la UI web y arrancar/detener el servicio HTTP.

## System Tray (Windows)
- Iniciar servicio
- Detener servicio
- Mostrar cola de impresion
- Enviar texto de prueba
- Configurar inicio con Windows
- Configurar si el servicio inicia automaticamente al abrir la app

## Etiquetas Brother QL-800 con SDK b-PAC
Este endpoint usa el SDK Brother b-PAC instalado en Windows mediante COM.
La etiqueta se disena en Brother P-touch Editor / b-PAC como plantilla `.lbx`; ahi defines el tamano de papel, orientacion, fuentes, codigos de barra y los nombres de objetos.

Este flujo es separado de `/printer`:
- `/printer` imprime tickets ESC/POS usando la impresora de tickets.
- `/label/brother` imprime etiquetas Brother usando la impresora de etiquetas configurada.

Requisitos:
- Driver de la Brother QL-800 instalado.
- Brother b-PAC SDK instalado.
- Plantilla `.lbx` creada con objetos nombrados, por ejemplo `cliente`, `folio`, `fecha`, `equipo`, `marca`, `modelo`, `serie`, `problema`.

Configurar impresora de etiquetas y carpeta de plantillas:
```powershell
$config = @{
  printerName = "Brother QL-810W"
  templateDir = "C:\Etiquetas"
} | ConvertTo-Json

Invoke-RestMethod http://127.0.0.1:5001/label/brother/config -Method Post -ContentType "application/json" -Body $config
```

Consultar configuracion y plantillas disponibles:
```powershell
Invoke-RestMethod http://127.0.0.1:5001/label/brother/config
```

Imprimir usando solo el nombre de plantilla:
```powershell
$label = @{
  templateName = "mantenimiento"
  copies = 1
  fields = @{
    cliente = "Contador Ivan De Jesus (UPGCH C.COMPRAS)"
    folio = "1713475"
    fecha = "06/04/2026"
    equipo = "LAPTOP"
    marca = "DELL"
    modelo = "INSPIRON"
    serie = "3VW3"
    problema = "EL EQUIPO VA CON UN PROBLEMA EN LA BISAGRA DE DISPLAY"
  }
} | ConvertTo-Json -Depth 5

Invoke-RestMethod http://127.0.0.1:5001/label/brother -Method Post -ContentType "application/json" -Body $label
```

Notas:
- El tamano de etiqueta se controla desde la plantilla `.lbx`, por ejemplo 29x90, 62x29, etc.
- Los nombres dentro de `fields` deben coincidir con los nombres de objetos de la plantilla.
- Tambien puedes enviar `templatePath` si necesitas usar una ruta completa de plantilla.
- Tambien puedes enviar `printerName` si quieres sobreescribir la impresora configurada solo en esa impresion.
- Puedes enviar `ignoreMissingObjects = $true` si quieres ignorar campos que no existan en la plantilla.

## Nota
- Dependencia local usada: `lib\escpos-coffee-4.1.0.jar` (embebida dentro de `dist\TicketPrinterServer.jar` al compilar).
- El servicio guarda la impresora elegida en `%APPDATA%\TicketPrinter\selected-printer.txt`.
- Para instalador `.exe` tipo setup, usa WiX + `jpackage --type exe` o empaqueta este app-image con Inno Setup/NSIS.


////
Para genenera y compilar

cd "C:\Users\Salvador A Cervantes\Documents\Plugin"
.\build-server.ps1

& "C:\Program Files\Java\jdk-26\bin\jpackage.exe" `
  --type app-image `
  --name TicketPrinterServerUI `
  --input dist `
  --main-jar TicketPrinterServer.jar `
  --main-class Main `
  --dest installer `
  --app-version 1.0.8
