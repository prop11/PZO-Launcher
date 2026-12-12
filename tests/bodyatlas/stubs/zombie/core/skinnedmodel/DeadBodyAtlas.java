package zombie.core.skinnedmodel;
public class DeadBodyAtlas {
    public static final DeadBodyAtlas instance = new DeadBodyAtlas();
    public int asked;
    public Object getBodyTexture(boolean female, String set, String state, zombie.iso.IsoDirections dir, int frame, float time) { asked++; return null; }
}
