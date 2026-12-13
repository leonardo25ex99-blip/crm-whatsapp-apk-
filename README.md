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

## (versión anterior) Usuarios y celular principal

Todo se guarda en el **celular principal** (SQLite), sin servidor de paga.

- **Administrador:** ve a todos los clientes, asigna contactos, edita etapas y plantillas y maneja el equipo (Resumen → 👥 Equipo).
- **Agente:** solo ve sus clientes. Entra con usuario y PIN.

**Agentes en su propio celular:** en el celular principal ve a Resumen → ⚙ → 📡 Compartir con mi equipo → Encender. Aparece una dirección como `192.168.1.50:8080`. En el celular del agente instala la misma app, toca "Conéctate a él", escribe la dirección y entra con su usuario y PIN. Tienen que estar en la misma red WiFi o conectados al hotspot del celular principal.
