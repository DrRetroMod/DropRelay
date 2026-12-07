# Otherwise nothing is reflected on by name.
# Started by name with app_process through the Thor's root service (PanelPower.kt, ScreenIds.kt).
-keep class app.droprelay.PanelPower { public static void main(java.lang.String[]); }
-keep class app.droprelay.ScreenIds { public static void main(java.lang.String[]); }
