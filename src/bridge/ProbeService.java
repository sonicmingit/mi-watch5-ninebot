package local.ninebot.bridge;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.*;
import android.util.Log;
import java.io.*;import java.net.*;import java.nio.charset.StandardCharsets;import java.security.MessageDigest;
import java.util.concurrent.*;import org.json.JSONObject;
/** Minimal OMS interoperability service. No account storage or vehicle commands. */
public class ProbeService extends Service {
 static final String DESCRIPTOR="com.heytap.wearable.oms.aidl.IWearableService",LISTENER="com.heytap.wearable.oms.aidl.IWearableListener";
 private static final String ACTION_PAIR="local.ninebot.bridge.PAIR";
 private static final String WATCH_PACKAGE="com.ninebot.ninebot";
 private static final int NOTIFICATION_ID=1;
 private static final String CHANNEL="relay";
 private static ProbeService instance;
 // The phone service also accepts external bindings. Only our activity stages a pairing request.
 private static String pendingHost;
 static volatile String key="";static volatile long expires;
 final CopyOnWriteArraySet<IBinder> listeners=new CopyOnWriteArraySet<>();
 final ArrayBlockingQueue<byte[]> outgoing=new ArrayBlockingQueue<>(32);
 final Handler handler=new Handler(Looper.getMainLooper());
 volatile boolean paired;volatile long heartbeat;volatile ServerSocket server;
 int peerVersion;String peerName="",peerNode;boolean watch;
 private long lastActivity;
 private int lastStartId;
 private volatile boolean destroyed;
 private SharedPreferences watchPreferences;
 private final SharedPreferences.OnSharedPreferenceChangeListener authorizationChanged=(preferences,name)->{
  if(watchAuthorized(this))finishPairing(DirectLink.active,"授权连接已结束，可独立使用手表");
 };
 boolean connected(){return paired&&SystemClock.elapsedRealtime()-heartbeat<15000&&SystemClock.elapsedRealtime()<expires;}
 static void status(Parcel p,int code){p.writeInt(code);p.writeString(code==0?"bridge transport ready":"bridge disconnected");}
 static void nestedStatus(Parcel p,int code){p.writeString("com.heytap.wearable.oms.common.Status");status(p,code);}
 void node(Parcel p){p.writeString(connected()?peerNode:"");nestedStatus(p,connected()?0:6);}
 interface Payload{void write(Parcel p);}
 void callback(int code,Payload payload){for(IBinder l:listeners){Parcel p=Parcel.obtain();try{p.writeInterfaceToken(LISTENER);payload.write(p);l.transact(code,p,null,IBinder.FLAG_ONEWAY);}catch(Exception e){listeners.remove(l);}finally{p.recycle();}}}
 void nodeChanged(){callback(connected()?1:2,p->{p.writeInt(1);node(p);});}
 void ack(int request,int result){handler.postDelayed(()->callback(4,p->{p.writeInt(request);p.writeInt(1);status(p,result);}),80);}
 static boolean permitted(byte[] bytes){try{if(bytes==null||bytes.length>65536)return false;String t=new JSONObject(new String(bytes,StandardCharsets.UTF_8)).optString("messageType");return t.equals("requestInitInfo")||t.equals("requestToken")||t.equals("checkLogin")||t.equals("refreshDeviceList");}catch(Exception e){return false;}}
 final Binder endpoint=new Binder(){protected boolean onTransact(int code,Parcel in,Parcel out,int flags)throws RemoteException{
  if(code==INTERFACE_TRANSACTION){out.writeString(DESCRIPTOR);return true;}
  String expected=watch?"com.ninebot.ninebot":"cn.ninebot.ninebot";boolean allowed=false;
  String[] packages=getPackageManager().getPackagesForUid(Binder.getCallingUid());if(packages!=null)for(String s:packages)if(expected.equals(s)||(watch&&"com.ninebot.ninebot.compat".equals(s))){allowed=true;expected=s;}
  if(!allowed)throw new SecurityException("Ninebot client required");in.enforceInterface(DESCRIPTOR);
  Log.i("NinebotBridgeProbe","client transaction="+code);
  if(code==1||code==2){String pkg=in.readString();if(!expected.equals(pkg))throw new SecurityException("Wrong caller");IBinder l=in.readStrongBinder();if(l!=null){if(code==1)listeners.add(l);else listeners.remove(l);}out.writeNoException();out.writeInt(1);status(out,0);return true;}
  if(code==4){in.readString();out.writeNoException();out.writeInt(1);node(out);return true;}
  if(code==3){in.readString();int request=in.readInt();String target=in.readString(),path=in.readString();byte[] bytes=in.createByteArray();int result=connected()&&peerNode.equals(target)&&(watch?"".equals(path):"command/message".equals(path))&&permitted(bytes)&&outgoing.offer(bytes)?0:6;out.writeNoException();out.writeInt(1);status(out,result);ack(request,result);Log.i("NinebotBridgeProbe","outgoing accepted="+(result==0));return true;}
  if(code==5||code==9||code==10){in.readString();int request=in.readInt();String target=in.readString();int result=connected()&&peerNode.equals(target)?0:6;out.writeNoException();out.writeInt(1);status(out,result);
   if(code==5)ack(request,result);
   else if(code==9)handler.postDelayed(()->callback(5,p->{p.writeInt(request);p.writeInt(1);p.writeInt(peerVersion);p.writeString(peerName);nestedStatus(p,result);}),80);
   else handler.postDelayed(()->callback(6,p->{p.writeInt(request);p.writeInt(1);p.writeInt(1);p.writeInt(1);nestedStatus(p,result);}),80);
   return true;}
  return super.onTransact(code,in,out,flags);
 }};
 static void requestPairing(Context context,String host){
  pendingHost=host;
  try{context.startService(new Intent(context,ProbeService.class).setAction(ACTION_PAIR));}
  catch(IllegalStateException|SecurityException e){pendingHost=null;throw e;}
 }
 static void cancelPairing(){
  pendingHost=null;
  if(instance!=null)instance.finishPairing(DirectLink.active,"已断开");
 }
 static boolean watchAuthorized(Context context){
  return WATCH_PACKAGE.equals(context.getPackageName())
    &&!context.getSharedPreferences(WATCH_PACKAGE,MODE_PRIVATE).getString("token","").isEmpty();
 }
 private Notification notice(String text){
  return new Notification.Builder(this,CHANNEL)
    .setSmallIcon(android.R.drawable.stat_notify_sync)
    .setContentTitle("九号桥接测试（非官方）").setContentText(text).build();
 }
 void pairingConnected(DirectLink link){
  if(DirectLink.active!=link||link.stopped)return;
  nodeChanged();
  getSystemService(NotificationManager.class).notify(NOTIFICATION_ID,notice("已配对 · 授权连接运行中，结束后自动消失"));
 }
 void finishPairing(DirectLink link,String state){
  if(link==null||link.service!=this||DirectLink.active!=link)return;
  stopForeground(STOP_FOREGROUND_REMOVE);
  DirectLink.stop(state);
  stopSelfResult(lastStartId);
 }
 public void onCreate(){
  super.onCreate();
  instance=this;
  lastActivity=SystemClock.elapsedRealtime();
  watch=getPackageManager().hasSystemFeature("android.hardware.type.watch");
  peerNode=watch?"adb-paired-phone":"adb-paired-watch";
  if(WATCH_PACKAGE.equals(getPackageName())){
   watchPreferences=getSharedPreferences(WATCH_PACKAGE,MODE_PRIVATE);
   watchPreferences.registerOnSharedPreferenceChangeListener(authorizationChanged);
  }
  new Thread(this::serve,"local-relay").start();
  handler.postDelayed(new Runnable(){public void run(){
   if(paired&&!connected()){
    paired=false;outgoing.clear();nodeChanged();
    Log.i("NinebotBridgeProbe","relay disconnected");
   }
   if(lastStartId!=0&&DirectLink.active==null&&!connected()&&listeners.isEmpty()&&SystemClock.elapsedRealtime()-lastActivity>300000){
    if(stopSelfResult(lastStartId))lastStartId=0;
   }
   handler.postDelayed(this,3000);
  }},3000);
 }
 void serve(){try{server=new ServerSocket(38765,8,InetAddress.getByName("127.0.0.1"));if(destroyed){server.close();return;}while(!server.isClosed()){try(Socket s=server.accept()){s.setSoTimeout(15000);DataInputStream in=new DataInputStream(s.getInputStream());DataOutputStream out=new DataOutputStream(s.getOutputStream());while(!s.isClosed()){String supplied=in.readUTF();if(key.isEmpty()||SystemClock.elapsedRealtime()>expires||!MessageDigest.isEqual(key.getBytes(StandardCharsets.UTF_8),supplied.getBytes(StandardCharsets.UTF_8)))break;
   String cmd=in.readUTF();byte[] response=new byte[0];
   if(cmd.equals("PING")){heartbeat=SystemClock.elapsedRealtime();response=("ready:"+listeners.size()).getBytes(StandardCharsets.UTF_8);}
   else if(cmd.equals("PAIR")){peerVersion=in.readInt();peerName=in.readUTF();heartbeat=SystemClock.elapsedRealtime();paired=true;handler.post(this::nodeChanged);response="ok".getBytes(StandardCharsets.UTF_8);}
   else if(cmd.equals("POLL")){heartbeat=SystemClock.elapsedRealtime();byte[] b=outgoing.poll();if(b!=null)response=b;}
   else if(cmd.equals("PUSH")){int n=in.readInt();if(n<1||n>65536)break;byte[] b=new byte[n];in.readFully(b);if(connected()&&!listeners.isEmpty()&&permitted(b)){handler.post(()->callback(3,p->{p.writeInt(1);p.writeInt(1);p.writeString("command/message");p.writeByteArray(b);p.writeString(peerNode);}));response="ok".getBytes(StandardCharsets.UTF_8);Log.i("NinebotBridgeProbe","incoming delivered");}}
   else if(cmd.equals("STOP")){paired=false;outgoing.clear();handler.post(this::nodeChanged);response="ok".getBytes(StandardCharsets.UTF_8);}
   out.writeInt(response.length);out.write(response);out.flush();if(cmd.equals("STOP"))break;}
  }catch(Exception ignored){if(!destroyed)Log.w("NinebotBridgeProbe","local request failed");}}}catch(Exception ignored){if(!destroyed)Log.e("NinebotBridgeProbe","relay unavailable");}}
 public IBinder onBind(Intent i){Log.i("NinebotBridgeProbe","service bound");return endpoint;}
 public int onStartCommand(Intent intent,int flags,int startId){
  lastStartId=startId;
  lastActivity=SystemClock.elapsedRealtime();
  if(intent==null||!ACTION_PAIR.equals(intent.getAction())||pendingHost==null)return START_NOT_STICKY;
  String host=pendingHost;
  pendingHost=null;
  if(watchAuthorized(this)){
   if(DirectLink.active!=null)finishPairing(DirectLink.active,"授权连接已结束，可独立使用手表");
   else stopSelfResult(startId);
   return START_NOT_STICKY;
  }
  try{
   getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel(CHANNEL,"九号授权调试",NotificationManager.IMPORTANCE_LOW));
   startForeground(NOTIFICATION_ID,notice("手机与手表同一 Wi-Fi，核对配对码后授权"));
   DirectLink.start(this,host);
  }catch(IllegalStateException|SecurityException e){
   DirectLink.state="无法开始配对，请重试";
   if(DirectLink.active==null)stopSelfResult(startId);
  }
  return START_NOT_STICKY;
 }
 public void onDestroy(){
  destroyed=true;
  if(watchPreferences!=null)watchPreferences.unregisterOnSharedPreferenceChangeListener(authorizationChanged);
  if(DirectLink.active!=null&&DirectLink.active.service==this){
   DirectLink.stop("已断开");
   stopForeground(STOP_FOREGROUND_REMOVE);
  }
  if(instance==this)instance=null;
  paired=false;key="";outgoing.clear();handler.removeCallbacksAndMessages(null);
  try{if(server!=null)server.close();}catch(IOException ignored){}
  super.onDestroy();
 }
}
