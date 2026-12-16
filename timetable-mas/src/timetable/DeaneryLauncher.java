package timetable;

import java.io.*;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * Запуск МАС деканата отдельным процессом Java по кнопке на сайте или команде «деканат» в консоли сервера.
 * Деканат остаётся самостоятельной платформой JADE: сам берёт занятость по HTTP и сам присылает консультации.
 */
final class DeaneryLauncher {
    private static final long TIMEOUT_S = 60;

    private final String source;
    private final File output;

    DeaneryLauncher(String source, File output) {
        this.source = source;
        this.output = output;
    }

    /** Пересчитать консультации. Одновременно работает только один деканат. Возвращает сообщение для человека. */
    synchronized Result run() {
        List<String> notes = new ArrayList<String>();
        try {
            String java = System.getProperty("java.home") + File.separator + "bin" + File.separator + "java";
            Process process = new ProcessBuilder(java, "-Dfile.encoding=UTF-8", "-cp", System.getProperty("java.class.path"),
                    Deanery.class.getName(), "-port", Integer.toString(freePort()), "-source", source,
                    "-out", output.getPath()).redirectErrorStream(true).start();
            process.getOutputStream().close();
            Thread reader = new Thread(() -> {
                try (BufferedReader in = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                    for (String line; (line = in.readLine()) != null;) {
                        if (!line.startsWith("[deanery]")) continue;
                        synchronized (notes) { notes.add(line.substring("[deanery]".length()).trim()); }
                    }
                } catch (IOException ignored) { }
            });
            reader.setDaemon(true);
            reader.start();
            if (!process.waitFor(TIMEOUT_S, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return new Result(false, "Деканат не ответил за " + TIMEOUT_S + " с");
            }
            reader.join(2000);
            String text;
            synchronized (notes) { text = String.join("\n", notes); }
            return new Result(process.exitValue() == 0, text.isEmpty() ? "Деканат завершился без сообщений" : text);
        } catch (IOException e) {
            return new Result(false, "Не удалось запустить деканат: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(false, "Запуск деканата прерван");
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) { return socket.getLocalPort(); }
    }

    static final class Result {
        final boolean ok;
        final String text;

        Result(boolean ok, String text) {
            this.ok = ok;
            this.text = text;
        }
    }
}
