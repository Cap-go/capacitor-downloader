package app.capgo.downloader;

import android.content.ComponentCallbacks2;
import android.content.pm.ApplicationInfo;
import android.os.Bundle;
import android.util.Log;
import androidx.activity.EdgeToEdge;
import com.getcapacitor.BridgeActivity;
import com.getcapacitor.CapConfig;

public class MainActivity extends BridgeActivity {

    private boolean downloaderE2E;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        String launchId = getIntent().getStringExtra("downloaderLaunchId");
        downloaderE2E = (getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0 &&
            "enabled".equals(getIntent().getStringExtra("downloaderE2E")) &&
            launchId != null && launchId.matches("[0-9a-f-]{36}");
        if (downloaderE2E) {
            config = new CapConfig.Builder(this).setAppendedUserAgentString("DownloaderE2E/" + launchId).create();
        }
        super.onCreate(savedInstanceState);
        EdgeToEdge.enable(this);
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (downloaderE2E && level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL && bridge != null) {
            Log.i("DownloaderE2E", "onTrimMemory RUNNING_CRITICAL");
            bridge.triggerWindowJSEvent("downloaderMemoryPressure");
        }
    }
}
