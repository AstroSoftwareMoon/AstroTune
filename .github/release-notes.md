<p align="center"><img src="https://github.com/AstroSoftwareMoon/AstroTune/blob/main/docs/banner.png?raw=true" alt="AstroTune" width="100%"></p>

# 🌙 AstroTune 2.0 · privada y anónima

Reproductor de música **sin cuenta, sin ubicación, sin micrófono, sin anuncios y sin telemetría**. Biblioteca, historial y ajustes viven solo en tu móvil, tele u ordenador.

<p align="center">
  <img src="https://github.com/AstroSoftwareMoon/AstroTune/blob/main/docs/media/opening.gif?raw=true" width="190">
  <img src="https://github.com/AstroSoftwareMoon/AstroTune/blob/main/docs/media/phone-tour.gif?raw=true" width="190">
  <img src="https://github.com/AstroSoftwareMoon/AstroTune/blob/main/docs/media/player-motion.gif?raw=true" width="190">
</p>

<p align="center"><img src="https://github.com/AstroSoftwareMoon/AstroTune/blob/main/docs/media/pc-tour.gif?raw=true" width="100%"></p>

## ⬇️ Descargas

| Plataforma | Archivo |
|---|---|
| 📱 Android (Android Auto, Chromecast, DLNA) | `*-android-universal.apk` (o el de tu arquitectura; `arm64-v8a` en casi todos) |
| 📺 Android TV / Google TV | `*-android-tv.apk` |
| 🪟 Windows 10/11 | `*-windows-x64-setup.exe` · `.msi` · `-portable.zip` |
| 🐧 Linux | `*-linux-amd64.deb` · `*-linux-x86_64.rpm` · `-portable.tar.gz` |
| 🍎 macOS Apple Silicon (M1 o superior) | `*-macos-apple-silicon.dmg` |
| 🍎 macOS Intel | `*-macos-intel.dmg` |

## 🔊 2.1.1

- **Google Home y Chromecast, rehecho por dentro**:
  - **Saltar canción es inmediato**: la que sonaba se calla al momento y entra la nueva. Antes se buscaban cuatro canciones antes de avisar al altavoz y mientras seguía sonando la vieja.
  - **Ya no se corta a mitad de canción**: el móvil podía borrar la canción que el altavoz estaba reproduciendo. Y si una se corta por internet, sigue desde el mismo segundo en vez de pasar a la siguiente.
  - **El móvil y el altavoz van siempre en la misma canción**: se comprueba cada segundo y, si no coinciden, se corrige solo.
  - **Conexión muerta detectada**: si el Wi-Fi se duerme y el altavoz deja de contestar, se reconecta en vez de mandar los saltos a ninguna parte.
  - Un vídeo, una llamada o quitar los auriculares en el móvil ya no paran la música del altavoz.
- **Letra junta arreglada** ("Yhoy,otrodíaenlaplaza…"): los espacios se recuperan comparando con las demás fuentes de la misma canción y, si no hay ninguna, separando las palabras.

## ✨ 2.1.0

- **Aleatorio con memoria**: el aleatorio ya no es una lotería en cada lista. Las canciones que no has oído hace tiempo (o nunca) tienden a salir antes, y las que has escuchado hoy se van al final. Sigue siendo aleatorio, pero las listas largas se recorren enteras y no te salen siempre las mismas.
- Vale para el botón de reproducir en aleatorio, el botón de aleatorio del reproductor y la app de PC.
- **Con "repetir todo" en aleatorio**, cada vuelta se baraja de nuevo en vez de repetir el mismo orden.

## 🛠️ 2.0.9

- **Menos cierres inesperados**: un error en algo que la app hace por detrás (una respuesta rara de un servidor, un altavoz que se va a mitad) ya no cierra la app con la música; se apunta en "Exportar diagnóstico" y la app sigue.
- **Cambiar el icono de la app funciona**: los iconos alternativos se buscaban con un nombre que no existía.
- Revisión completa: las 1.161 pruebas automáticas pasan y el análisis de Android no encuentra errores.

- **Ya no suena a la vez en el móvil y en el Google Home**: si la conexión con el altavoz se corta (el Wi-Fi del móvil ahorrando batería con la pantalla apagada), el móvil la recupera sola sin hacer ruido. Si el altavoz se para de verdad, el móvil se queda en pausa en vez de ponerse a sonar.
- **El móvil mantiene el Wi-Fi despierto mientras suena música**, así la conexión con el altavoz y la música por internet no se caen con la pantalla apagada.
- **Saltar desde el propio altavoz**: el Google Home/Chromecast recibe la canción con la anterior y las dos siguientes como su propia cola. Sus botones, la pantalla de un Nest Hub o "Ok Google, siguiente/anterior canción" cambian de canción y el móvil le sigue. Además, entre canciones ya no hay corte: el altavoz tiene la siguiente preparada.
- Sin fundido entre canciones mientras se envía a un altavoz (el altavoz pone una canción cada vez).

- **Firma fija de AstroTune**: desde esta versión, las siguientes se instalan encima sin perder nada. Esta última vez hay que desinstalar la anterior (exporta antes tus datos en Ajustes → Descargas y almacenamiento → Copia de seguridad, e impórtalos después).
- Fuera la última nota que invitaba a dar estrella o apoyar a OpenTune.

## 🛠️ 2.0.6

- **Aleatorio de verdad en listas largas**: al abrir una lista, la app enseña primero las 100 primeras canciones mientras carga el resto, y si le dabas a aleatorio (o a reproducir) en ese momento solo entraban esas 100, que se repetían una y otra vez. Ahora espera a tener la lista entera (unos segundos como mucho, con el aviso "Cargando la lista entera…") y baraja todas.

## 🛠️ 2.0.5

- **Aviso de nueva versión una sola vez**: cuando sale una versión en GitHub te avisa una vez (notificación o aviso en la app); luego queda en Ajustes → Acerca de → Actualizaciones.

## 🛠️ 2.0.4

- **Google Home / Chromecast / DLNA ya no salta canciones a mitad**: el móvil pasa el audio al altavoz a trozos de 1 MB y, si YouTube corta, sigue desde el mismo punto con un enlace nuevo. Si aun así el altavoz se atasca, la canción se vuelve a cargar donde iba (hasta 3 veces) antes de pasar a la siguiente.

## 🛠️ 2.0.3

- **PC ya no se cierra al bajar** por las páginas (el cristal líquido se dibujaba dentro de sí mismo).
- **Windows**: fuera los botones de cerrar, maximizar y minimizar de Windows que asomaban a la derecha sin poder pulsarse; se usan los de la app, arriba a la izquierda.

## 🛠️ 2.0.2

- **PC en español** por defecto (sigue el idioma del ordenador) y con selector de idioma en Ajustes → Apariencia.
- **Liquid Glass en PC**: la barra del reproductor es una cápsula flotante de cristal líquido que dobla lo que pasa por debajo, como en el móvil.
- **Windows**: arreglada la letra rara (salía Times New Roman); ahora usa Segoe UI.
- **Instalador de Windows sin permiso de administrador**: se instala solo para tu usuario, sin el aviso de un .msi con nombre raro.

## 🛠️ 2.0.1

- **Letras palabra a palabra**: ya no salen las palabras pegadas ("Quememueroportide..."); se recuperan los espacios.
- **Nueva página Privacidad y seguridad** en Ajustes: bloqueo de la app, ocultar en recientes, modo invitado, sin conexión, borrado del historial y qué servidores se usan.
- **Vincular un dispositivo**: Ordenador explica AstroTune para PC; fuera el reproductor web y los enlaces de OpenTune.
- **Acerca de**: un crédito a OpenTune sin enlaces; fuera Discord, estrella en GitHub, donaciones y avisos.

## ✨ Novedades de la 2.0

- **AstroTune para PC, hecha desde la app de Android.** Ya no hay versión en Rust: la de Windows, macOS y Linux compila el mismo código que el móvil (YouTube Music, letras de todas las fuentes, ajustes, mixes diarios, estadísticas) y se ve igual: dock y barra lateral con cristal, reproductor con el color de la carátula, letras sincronizadas, cola, radio, complementos de audio sin pérdida (FLAC), Discord y Last.fm.
- **Reproduce como el móvil.** El audio se pide con las mismas identidades y en el mismo orden que la app de Android, cada enlace se prueba antes de usarlo y, si YouTube corta a mitad, sigue desde el mismo punto con un enlace nuevo.
- **Volumen al enviar**: con Google Home, Chromecast o DLNA, los botones de volumen del móvil suben y bajan el altavoz.
- Arreglado que algunas canciones se saltaran a mitad (SponsorBlock y reintentos).

## 🔒 Privacidad y seguridad

- Sin cuenta, sin registro, sin identificador de instalación.
- Modo sin conexión, modo invitado y borrado automático del historial.
- Código abierto (GPL-3.0) y `SHA256SUMS.txt` para comprobar cada descarga.

## ⚠️ Importante

Las builds no llevan certificado de pago: **Windows SmartScreen** y **macOS Gatekeeper** pueden avisar (en macOS: clic derecho → Abrir). Los APK de Android llevan una firma fija de AstroTune desde la 2.0.7: se actualizan encima sin perder datos. Alexa no admite emisión directa: úsala como altavoz Bluetooth.
