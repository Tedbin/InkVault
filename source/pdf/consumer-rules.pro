# Keep PdfBlockReader and its JNI-invoked callback method readAt(long, int)
-keep interface com.inkvault.source.pdf.PdfBlockReader {
    public byte[] readAt(long, int);
}
-keep class * implements com.inkvault.source.pdf.PdfBlockReader {
    public byte[] readAt(long, int);
}
