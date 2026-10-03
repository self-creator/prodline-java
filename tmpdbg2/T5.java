import java.util.regex.*;
public class T5 { public static void main(String[] a){
  Pattern p = Pattern.compile("^(\\d+)_");
  Matcher m = p.matcher("12_ab");
  System.out.println("groupCount()=" + p.groupCount() + " matches=" + m.matches() + " g1=" + m.group(1));
} }
