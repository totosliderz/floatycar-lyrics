# FloatyCar Lyrics

Fork de Auto Lyrics: letras sincronizadas en Android Auto y ventana flotante. Responde en español, simple y directo. Detalle técnico en `DEVELOPMENT.md`.

## Versión y commits
- Toto hace commit con GitHub Desktop escribiendo solo `.` en Summary. Los hooks de `.githooks/` arman el mensaje, suben la versión (`versionName` y `versionCode` en `app/build.gradle.kts`) y escriben `CAMBIOS.md`.
- Al terminar un cambio, anota en `.cambios` (no se sube a GitHub) qué funcionalidad cambió: palabras simples, una línea por cambio, sin nombres de archivo. No edites `CAMBIOS.md` ni subas la versión a mano.
- Cambio grande: Toto escribe la versión nueva en `versionName` de `app/build.gradle.kts` (ej. `3.0`) antes del commit; si viene cambiada, se respeta.
- Cada PC necesita una vez: `git config core.hooksPath .githooks`.
