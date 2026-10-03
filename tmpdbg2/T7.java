import java.util.regex.*;
public class T7 {
  static void t(String pat, String in, boolean expect) {
    boolean r;
    try { r = Pattern.compile(pat).matcher(in).matches(); } catch (Throwable t2) { r = false; System.out.print("EX "); }
    System.out.println((r==expect?"OK ":"BAD") + " matches(\"" + pat + "\", \"" + in + "\") = " + r + " (期望 " + expect + ")");
  }
  public static void main(String[] a){
    t("^a+$", "aaa", true);        // + 量词
    t("^a+$", "a", true);          // + 至少一次
    t("^ab*c$", "abc", true);      // * 量词
    t("^ab?c$", "abc", true);      // ? 量词
    t("^a{2,}$", "aaa", true);     // {n,} 量词
    t("^abc$", "abc", true);       // 无量词对照
    t("^[0-9][0-9][0-9]$", "123", true); // 显式重复,无量词
    t("^nar[0-9][0-9][.]mp3$", "nar01.mp3", true); // 我们的G2实际pattern(带+会挂)
  }
}
