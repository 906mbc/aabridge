package com.giga.aabridge.aa;

import androidx.car.app.AppManager;
import androidx.car.app.CarContext;
import androidx.car.app.Screen;
import androidx.car.app.model.Action;
import androidx.car.app.model.ActionStrip;
import androidx.car.app.model.Template;
import androidx.car.app.navigation.model.NavigationTemplate;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleEventObserver;

import com.giga.aabridge.core.BridgeLog;
import com.giga.aabridge.input.InputChannel;
import com.giga.aabridge.input.ShellInput;
import com.giga.aabridge.priv.ShizukuBridge;

/**
 * 唯一的 AA 界面：模板只画车机侧的边框/按钮，中间区域由宿主把 Surface 交给
 * AppManager 的 SurfaceCallback，BridgeSurface 再把目标 app 搬上去。
 *
 * <p>InputChannel 在这里注入。自检阶段用 LogInput，正式使用换成 ShellInput；
 * 换注入方式不需要动 BridgeSurface / BridgeDisplay / TargetLauncher。
 */
public final class BridgeScreen extends Screen {

    private final BridgeSurface surfaceBridge;

    public BridgeScreen(CarContext carContext) {
        super(carContext);
        InputChannel input = new ShellInput(carContext);
        surfaceBridge = new BridgeSurface(carContext, input);
        carContext.getCarService(AppManager.class).setSurfaceCallback(surfaceBridge);
        // 提前把建屏服务绑上：AA 递 Surface 之前就开始，省掉那 1-2 秒空窗。
        // 空窗里宿主 Surface 没内容，AA 会画自己的主界面 → 车机上看到「无限嵌套」。
        // done 传空：真正的建屏仍由 onSurfaceAvailable 触发，这里只是预热。
        ShizukuBridge.ensure(carContext, () -> BridgeLog.i("建屏服务预热完成"));
        getLifecycle().addObserver((LifecycleEventObserver) (source, event) -> {
            if (event == Lifecycle.Event.ON_DESTROY) {
                BridgeLog.i("Screen 销毁，释放虚拟屏");
                surfaceBridge.release();
            }
        });
        BridgeLog.i("Screen 建立，SurfaceCallback 已注册");
    }

    @Override
    public Template onGetTemplate() {
        return new NavigationTemplate.Builder()
                .setActionStrip(new ActionStrip.Builder().addAction(Action.BACK).build())
                .build();
    }
}
