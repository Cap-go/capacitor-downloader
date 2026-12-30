package app.capgo.downloader;

import android.content.pm.ApplicationInfo;
import android.os.Bundle;
import androidx.activity.EdgeToEdge;
import com.getcapacitor.BridgeActivity;
import com.getcapacitor.CapConfig;

public class MainActivity extends BridgeActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        if ((getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0 &&
            "enabled".equals(getIntent().getStringExtra("downloaderE2E"))) {
            config = new CapConfig.Builder(this).setAppendedUserAgentString("DownloaderE2E").create();
        }
        super.onCreate(savedInstanceState);
        EdgeToEdge.enable(this);
    }
}
