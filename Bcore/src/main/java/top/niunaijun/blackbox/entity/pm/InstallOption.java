package top.niunaijun.blackbox.entity.pm;

import android.os.Parcel;
import android.os.Parcelable;


public class InstallOption implements Parcelable {
    public static final int FLAG_SYSTEM = 1;
    public static final int FLAG_STORAGE = 1 << 1;

    public static final int FLAG_URI_FILE = 1 << 3;

    /** Restore from a backup: the split APKs come from this folder instead of from the phone's own copy of the app. */
    public static final int FLAG_SPLITS_DIR = 1 << 4;

    public int flags = 0;

    /** Only meaningful with {@link #FLAG_SPLITS_DIR}. May point to a folder with no APKs (an app without splits). */
    public String splitsDir;

    public static InstallOption installBySystem() {
        InstallOption installOption = new InstallOption();
        installOption.flags = installOption.flags | FLAG_SYSTEM;
        return installOption;
    }

    public static InstallOption installByStorage() {
        InstallOption installOption = new InstallOption();
        installOption.flags = installOption.flags | FLAG_STORAGE;
        return installOption;
    }



    /** Install a base APK taken from a backup; its split APKs (if any) are the *.apk files of [splitsDir]. */
    public static InstallOption installFromBackup(String splitsDir) {
        InstallOption installOption = new InstallOption();
        installOption.flags = FLAG_STORAGE | FLAG_SPLITS_DIR;
        installOption.splitsDir = splitsDir;
        return installOption;
    }

    public InstallOption makeUriFile() {
        this.flags |= FLAG_URI_FILE;
        return this;
    }

    public boolean isFlag(int flag) {
        return (flags & flag) != 0;
    }

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        dest.writeInt(this.flags);
        dest.writeString(this.splitsDir);
    }

    public InstallOption() {
    }

    protected InstallOption(Parcel in) {
        this.flags = in.readInt();
        this.splitsDir = in.readString();
    }

    public static final Parcelable.Creator<InstallOption> CREATOR = new Parcelable.Creator<InstallOption>() {
        @Override
        public InstallOption createFromParcel(Parcel source) {
            return new InstallOption(source);
        }

        @Override
        public InstallOption[] newArray(int size) {
            return new InstallOption[size];
        }
    };
}
