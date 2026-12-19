# Keep PdfBlockReader and its JNI-invoked callback method readAt(long, int)
-keep interface com.absolutex.source.pdf.PdfBlockReader {
    public byte[] readAt(long, int);
}
-keep class * implements com.absolutex.source.pdf.PdfBlockReader {
    public byte[] readAt(long, int);
}
