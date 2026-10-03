import prodline.plugins.StoryboardGate;
import prodline.kernel.Capability;
import java.util.*;
public class T17d {
  public static void main(String[] a){
    var r = StoryboardGate.check(Map.of(
      "storyboard","tmpdbg3/sb.json","charsDir","tmpdbg3/角色卡",
      "scenesDir","tmpdbg3/场景库","requireVisualBasis",true));
    System.out.println(r.status()+" "+r.data());
  }
}
