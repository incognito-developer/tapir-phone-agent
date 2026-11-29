# The hand's entry point is started by name from app_process, and the server side is only
# reached through reflection-free static calls from there; keep it whole if the host minifies.
-keep class app.tapir.agent.hand.server.HandMain { public static void main(java.lang.String[]); }
-keep class app.tapir.agent.hand.server.** { *; }
-keep class app.tapir.agent.hand.IHandService** { *; }
