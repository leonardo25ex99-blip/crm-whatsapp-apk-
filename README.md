# CRM WhatsApp (APK)

CRM para WhatsApp que funciona solo en el celular, sin servidor. Los mensajes se mandan desde tu WhatsApp o WhatsApp Business.

## Qué trae

- **Embudo kanban**: columnas por etapa con flechas ◀ ▶ para mover clientes. Si dejas presionada una tarjeta, eliges a qué etapa pasa. Las etapas se pueden editar, ordenar y marcar como "ganado" o "perdido".
- **Contactos**: buscador, filtro por etiqueta, valor del negocio y notas. Puedes agregarlos desde tu agenda o **compartir un contacto desde WhatsApp hacia la app**.
- **Ficha del cliente**: botones de WhatsApp, plantilla y llamada, más historial automático de cada mensaje, cambio de etapa y nota.
- **Seguimientos**: botones rápidos (mañana, 3 días, 1 semana) o fecha exacta, con notificación a la hora indicada. Siguen activos después de reiniciar el celular.
- **Respuestas rápidas** con variables: `{nombre}`, `{primer_nombre}`, `{valor}`, `{etapa}`, `{negocio}`.
- **Difusión**: manda una plantilla a todos los contactos de una etiqueta, uno por uno, sin riesgo de bloqueo.
- **Resumen**: dinero en proceso, ventas ganadas, % de cierre, seguimientos vencidos y contactos por etapa.
- **Respaldo**: exporta e importa CSV (se abre en Excel).
- **Ajustes**: nombre del negocio, lada (52 por defecto) y qué app usar (WhatsApp o Business).

## Cómo sacar la APK (sin instalar Android Studio)

1. En GitHub crea un repositorio nuevo, por ejemplo `crm-whatsapp`. Si prefieres que la llave de firma no quede pública, hazlo **privado**.
2. Sube todo el contenido de esta carpeta, incluida la carpeta oculta `.github`:
   ```
   git init && git add . && git commit -m "CRM WhatsApp"
   git branch -M main
   git remote add origin https://github.com/leonardo25ex99-blip/crm-whatsapp-apk-.git
   git push -u origin main
   ```
3. Entra a la pestaña **Actions** y espera de 4 a 6 minutos a que termine "Compilar APK".
4. Ve a **Releases → "CRM WhatsApp (última versión)"** y descarga `CRM-WhatsApp.apk` desde el celular.
5. Instálala. Android te pedirá permitir apps de origen desconocido.

Cada vez que hagas push se genera una APK nueva firmada con la misma llave (`app/crm.keystore`), así que se instala encima sin perder datos.

## Compilar en tu PC (opcional)

Abre la carpeta en Android Studio y usa **Build → Build APK(s)**. Necesitas JDK 17.

## Notas

- Los datos quedan guardados solo en el celular (SQLite). Haz respaldos con Contactos → ⋮ → Exportar CSV.
- La app abre el chat con el mensaje ya escrito y tú le das enviar. No manda mensajes automáticos, así que no viola las reglas de WhatsApp.
- Importar CSV acepta las columnas: `nombre, telefono, etapa, etiquetas, valor, notas`.

## Servidor con la API oficial de WhatsApp (Meta)

La app se conecta a un servidor (carpeta `server/`, Node.js) que recibe y envía los mensajes por la API oficial de WhatsApp Cloud. Ahí se guardan clientes, usuarios, mensajes, etapas y plantillas.

### 1. Publicar el servidor en Railway
1. railway.com → New Project → Deploy from GitHub repo → este repositorio.
2. En el servicio: Settings → Root Directory = `server`.
3. Agrega un Volume con mount path `/data`.
4. Settings → Networking → Generate Domain. Esa es la dirección de tu servidor.
5. En Variables agrega:
   - `WA_TOKEN`: token permanente de un usuario del sistema (Meta Business → Usuarios del sistema).
   - `WA_PHONE_NUMBER_ID`: identificador del número (WhatsApp → Configuración de la API).
   - `WA_VERIFY_TOKEN`: una palabra secreta que tú inventes.
   - `WA_WABA_ID`: identificador de la cuenta de WhatsApp Business (para usar plantillas).
   - `WA_APP_SECRET` (opcional): secreto de la app de Meta, para validar los mensajes.

### 2. Conectar el webhook en Meta
developers.facebook.com → tu app → WhatsApp → Configuración → Webhook:
- URL de devolución de llamada: `https://TU-DOMINIO/webhook`
- Token de verificación: el mismo `WA_VERIFY_TOKEN`
- Suscríbete al campo **messages**.

### 3. Entrar desde la app
Escribe la dirección del servidor, un usuario y una contraseña. La primera vez quedas como administrador. Luego crea a tus agentes en Resumen → 👥 Equipo.

**Regla de WhatsApp:** puedes contestar libremente dentro de las 24 horas siguientes al último mensaje del cliente. Después, o para escribirle primero, solo se pueden mandar plantillas aprobadas en Meta. La app te avisa y te deja elegirlas.
