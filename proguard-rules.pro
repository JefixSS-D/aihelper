# ---------------------------------------------------------------------------------------------
# AI Helper: защита сборки.
# Переименовываем классы и методы, убираем отладочную информацию (имена файлов и номера строк).
# Ничего не удаляем и не оптимизируем, чтобы ничего не сломать в рантайме.
# ---------------------------------------------------------------------------------------------

-dontshrink
-dontoptimize
-dontnote
-dontwarn **
-dontusemixedcaseclassnames
-dontskipnonpubliclibraryclassmembers

# Подписи (нужны Gson для generic-типов), исключения и внутренние классы оставляем.
# SourceFile / LineNumberTable / LocalVariableTable НЕ сохраняем: декомпилятор их не увидит.
-keepattributes Signature,Exceptions,InnerClasses,EnclosingMethod,*Annotation*

# ---- Точка входа Fabric (имя класса прописано в fabric.mod.json) ----
-keep class local.aihelper.AiHelperClient { *; }

# ---- Имена полей и констант enum должны остаться: Gson (config.json, stats.json, auth.json,
#      gaps.json) и обратная совместимость конфигов. Классы при этом переименовываются. ----
-keepclassmembers class * { <fields>; }
-keepclassmembers enum * { *; }

# Вложенные классы (records, enum-ы, карточки, сохранённые состояния) не трогаем:
# их имена и методы нужны Gson, record-механике и рефлексии.
-keepclassmembers class local.aihelper.*$* { *; }
-keepclassmembers class local.aihelper.*$*$* { *; }

# ---- UI, отрисовка, AWT/Swing, отражение, клавиши, обновления: имена методов нужны как есть,
#      потому что их вызывает Minecraft, Java AWT или рефлексия по строковым именам. ----
-keepclassmembers class local.aihelper.AiScreen { *; }
-keepclassmembers class local.aihelper.AiScreen$* { *; }
-keepclassmembers class local.aihelper.StealthCursorScreen { *; }
-keepclassmembers class local.aihelper.StealthOverlay { *; }
-keepclassmembers class local.aihelper.StealthOverlay$* { *; }
-keepclassmembers class local.aihelper.SwingCanvas { *; }
-keepclassmembers class local.aihelper.SwingCanvas$* { *; }
-keepclassmembers class local.aihelper.VirtualInput { *; }
-keepclassmembers class local.aihelper.AiMenuView { *; }
-keepclassmembers class local.aihelper.AiChatButton { *; }
-keepclassmembers class local.aihelper.Keys { *; }
-keepclassmembers class local.aihelper.PanicMode { *; }
-keepclassmembers class local.aihelper.PanicMode$* { *; }
-keepclassmembers class local.aihelper.WinCapture { *; }
-keepclassmembers class local.aihelper.WinCapture$* { *; }
-keepclassmembers class local.aihelper.Updater { *; }
-keepclassmembers class local.aihelper.Updater$* { *; }

# ---- Все переименованные классы собираем в один короткий пакет: структура проекта скрыта. ----
-repackageclasses 'x'
